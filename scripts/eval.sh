#!/usr/bin/env bash
# 一键跑评测。IntelliJ 里 .run/ 下的「评测 · xxx」运行配置调的就是它，终端里也能直接用：
#
#   scripts/eval.sh check        免费自检：数据集有没有过期、harness 自己有没有坏（约 1 分钟，含编译）
#   scripts/eval.sh quick        第一层 + 第二层，每题跑 1 次（248 题，估计 1～1.5 小时，花钱；只看有没有大面积挂，第二层指标不可信）
#   scripts/eval.sh layer1       第一层 + 第二层，每题跑 3 次（估计 3～4 小时，花钱；结论以这个为准）
#   scripts/eval.sh layer3       第三层 LLM 裁判：校准 + 开放题（花钱；裁判默认 deepseek/deepseek-v4-pro）
#   scripts/eval.sh compaction   压缩摘要两种方式对比（很贵，整段发送每次约 33 万 token）
#   scripts/eval.sh all          layer1 → layer3 依次跑
#
# 预设后面可以接任意 -D 参数，原样传给 mvn，例如：
#   scripts/eval.sh layer1 -Dpaicli.eval.cases=count-needs-tool,hef-2-truncate-number
#   scripts/eval.sh layer1 -Dpaicli.eval.baseline=docs/eval/baseline-glm-5.3.json
#
# 环境变量：
#   PAICLI_MVN            mvn 路径（默认：PATH 上的 mvn，没有就用 IntelliJ 内置的 Maven）
#   EVAL_JUDGE_PROVIDER   第三层 / 压缩评测的裁判 provider（默认 deepseek，必须和被测不是同一个模型）
#   EVAL_JUDGE_MODEL      裁判模型（默认 deepseek-v4-pro）
#
# 设计上的几个取舍：
# 1. 编译产物放在仓库外的一次性目录（~/.cache/paicli-eval/build-*），跑完删掉。
#    用户常在别的会话里同时跑 mvn test；在 target/ 里编译会让对方的 surefire 中途找不到类，
#    付费评测跑一半挂掉等于白花钱。报告仍写到 target/eval-reports/，基线（latest-*.json）照常延续。
# 2. 付费评测前先跑免费的 EvalDatasetTest。数据集过期（ROTTED）时直接停：
#    拿过期的答案键去花钱，分数降了也分不清是模型退化还是题目坏了。
# 3. 付费评测期间用 caffeinate 阻止空闲睡眠（合盖仍会睡，长评测别合盖）；跑完发系统通知。
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO" || exit 1

preset="${1:-}"
if [[ -z "$preset" || "$preset" == "-h" || "$preset" == "--help" ]]; then
  sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
fi
shift
extra=("$@")

# ---------------------------------------------------------------- mvn

if [[ -n "${PAICLI_MVN:-}" ]]; then
  MVN="$PAICLI_MVN"
elif command -v mvn >/dev/null 2>&1; then
  MVN="$(command -v mvn)"
else
  MVN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"
fi
if [[ ! -x "$MVN" ]]; then
  echo "找不到 mvn：${MVN}（可用 PAICLI_MVN 指定）" >&2
  exit 1
fi

JUDGE_PROVIDER="${EVAL_JUDGE_PROVIDER:-deepseek}"
JUDGE_MODEL="${EVAL_JUDGE_MODEL:-deepseek-v4-pro}"
JUDGE_ARGS=(-Dpaicli.eval.judge.provider="$JUDGE_PROVIDER" -Dpaicli.eval.judge.model="$JUDGE_MODEL")

# ---------------------------------------------------------------- 预设

# 每个阶段一行：「显示名|测试选择器|额外参数（空格分隔）」
stages=()
paid=1
case "$preset" in
  check)
    paid=0
    stages=("免费自检|EvalDatasetTest|") ;;
  quick)
    stages=("第一层（每题 1 次）|Layer1EvalTest|-Dpaicli.eval.repeats=1") ;;
  layer1)
    stages=("第一层（每题 3 次）|Layer1EvalTest|") ;;
  layer3)
    stages=("第三层 LLM 裁判|Layer3JudgeTest|${JUDGE_ARGS[*]}") ;;
  compaction)
    stages=("压缩摘要对比|CompactionSummaryEvalTest|${JUDGE_ARGS[*]}") ;;
  all)
    stages=("第一层（每题 3 次）|Layer1EvalTest|"
            "第三层 LLM 裁判|Layer3JudgeTest|${JUDGE_ARGS[*]}") ;;
  *)
    echo "不认识的预设：${preset}（可选 check / quick / layer1 / layer3 / compaction / all）" >&2
    exit 2 ;;
esac

if (( paid )); then
  if [[ ! -f .env ]]; then
    echo "项目根没有 .env，付费评测拿不到 API Key。先 cp .env.example .env 并填上 Key。" >&2
    exit 1
  fi
  stages=("免费自检（付费评测前的闸门）|EvalDatasetTest|" "${stages[@]}")
fi

# ---------------------------------------------------------------- 隔离编译目录 + 日志

started_at=$(date +%s)
run_id="$(date +%Y%m%d-%H%M%S)"
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/paicli-eval"
BUILD_DIR="$CACHE/build-$run_id-$$"
REPORT_DIR="$REPO/target/eval-reports"
LOG="$REPORT_DIR/run-$preset-$run_id.log"
mkdir -p "$BUILD_DIR" "$REPORT_DIR"
marker="$BUILD_DIR/.started"
touch "$marker"

cleanup() { rm -rf "$BUILD_DIR"; }
trap cleanup EXIT
trap 'echo; echo "已中断。"; exit 130' INT TERM

# 付费评测动辄几个小时，期间别让机器空闲睡眠
if (( paid )) && command -v caffeinate >/dev/null 2>&1; then
  caffeinate -i -w $$ &
fi

notify() {
  command -v osascript >/dev/null 2>&1 || return 0
  osascript -e "display notification \"$2\" with title \"yagent 评测\" subtitle \"$1\"" >/dev/null 2>&1 || true
}

{
  echo "评测预设：$preset    开始：$(date '+%Y-%m-%d %H:%M:%S')"
  echo "mvn：$MVN"
  echo "编译目录（跑完删除）：$BUILD_DIR"
  echo "日志：$LOG"
  if [[ "$preset" == layer3 || "$preset" == all || "$preset" == compaction ]]; then
    echo "裁判：$JUDGE_PROVIDER / ${JUDGE_MODEL}（可用 EVAL_JUDGE_PROVIDER / EVAL_JUDGE_MODEL 换）"
  fi
  (( ${#extra[@]} )) && echo "额外参数：${extra[*]}"
  echo
} | tee "$LOG"

# ---------------------------------------------------------------- 逐阶段跑

status=0
failed_stage=""
for stage in "${stages[@]}"; do
  IFS='|' read -r name selector stage_args <<<"$stage"
  args=(test -Dtest="$selector" -DskipTests=false -Dpaicli.build.dir="$BUILD_DIR")
  [[ "$selector" != EvalDatasetTest ]] && args+=(-Dpaicli.eval=true)
  # shellcheck disable=SC2206  # stage_args 是上面写死的 -D 参数，按空格拆分是有意的
  [[ -n "$stage_args" ]] && args+=($stage_args)
  # 自检不吃 cases / repeats 之类的过滤参数，只有付费阶段接额外参数
  [[ "$selector" != EvalDatasetTest ]] && (( ${#extra[@]} )) && args+=("${extra[@]}")

  echo "━━━━━━━━ $name ━━━━━━━━" | tee -a "$LOG"
  echo "mvn ${args[*]}" | tee -a "$LOG"
  stage_start=$(date +%s)
  "$MVN" -B "${args[@]}" 2>&1 | tee -a "$LOG"
  rc=${PIPESTATUS[0]}
  echo "（$name 用时 $(( ($(date +%s) - stage_start) / 60 )) 分 $(( ($(date +%s) - stage_start) % 60 )) 秒，退出码 ${rc}）" | tee -a "$LOG"
  echo | tee -a "$LOG"

  if (( rc != 0 )); then
    status=$rc
    failed_stage="$name"
    if [[ "$selector" == EvalDatasetTest && $paid -eq 1 ]]; then
      echo "免费自检没过：答案键可能已随代码改坏（ROTTED），或 harness 本身有问题。" | tee -a "$LOG"
      echo "先修数据集再跑付费评测，否则分数变化分不清是模型退化还是题目过期。" | tee -a "$LOG"
    fi
    break
  fi
done

# ---------------------------------------------------------------- 汇总

elapsed=$(( $(date +%s) - started_at ))

# mvn 退出码 0 只说明命中率没低于下限，不等于每道题都过了：把各层的命中率从日志里摘出来放进汇总。
# 2026-10-19 之前这里只印「全部通过」，quick 挂了 3 道、第三层挂了 1 道时也这么写
rates=""
layer=""
while IFS= read -r line; do
  case "$line" in
    第*评测结果*) layer="${line%%评测结果*}" ;;
    命中率\ *) rates+="  ${layer:-评测}：${line}"$'\n' ;;
    校准一致率*) rates+="  第三层裁判${line}"$'\n' ;;
  esac
done < "$LOG"

{
  echo "━━━━━━━━ 汇总 ━━━━━━━━"
  echo "总用时：$(( elapsed / 60 )) 分 $(( elapsed % 60 )) 秒"
  reports=$(find "$REPORT_DIR" -maxdepth 1 -type f \( -name '*.json' -o -name '*.md' \) \
            ! -name 'latest*' -newer "$marker" 2>/dev/null | sort)
  if [[ -n "$reports" ]]; then
    echo "本次产出的报告："
    echo "$reports" | sed "s|^$REPO/|  |"
    echo "  每次尝试的完整对话在同名目录下（target/eval-reports/<报告名>/）"
  fi
  echo "完整日志：${LOG#$REPO/}"
  [[ -n "$rates" ]] && printf '各层结果：\n%s' "$rates"
  if (( status == 0 )); then
    echo "结果：各阶段都跑完了，命中率没低于下限。这不等于每道题都过了，失败的题看上面各层的表"
  else
    echo "结果：「${failed_stage}」失败（退出码 ${status}）。命中率低于下限也算失败，往上翻日志看是哪个套件。"
  fi
} | tee -a "$LOG"

if (( status == 0 )); then
  notify "$preset 跑完了" "用时 $(( elapsed / 60 )) 分钟，各层命中率见日志末尾"
else
  notify "$preset 失败" "$failed_stage 没过，看日志"
fi
exit "$status"
