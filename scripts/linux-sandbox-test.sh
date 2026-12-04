#!/usr/bin/env bash
# 在 Docker 的 Linux 容器里跑命令沙箱的测试：本机是 macOS 时验证 Linux 版（bubblewrap）用。
#
# 用法：scripts/linux-sandbox-test.sh [ubuntu|debian11] [测试类...]
#   ubuntu   （默认）eclipse-temurin:21-jdk（Ubuntu）+ 发行版自带的新版 bubblewrap
#   debian11 Debian 11 + bubblewrap 0.4.1：没有 --perms，验证老版本兼容（RHEL 8/9 也是 0.4）
# 不给测试类时跑四个沙箱测试类。
#
# 需要 Docker。容器要 --privileged 才能在里面建命名空间、挂 /proc；普通容器里 bwrap 挂不了 /proc，
# 沙箱会退回无沙箱执行，Linux 的执行测试全部跳过——那是预期行为，不是通过。
# 测试以普通用户 tester（uid 1000）运行；class 和本地 Maven 仓库只读挂载，不在容器里编译，不碰 target/ 以外的东西。
# 本机 mvn 不在 PATH 上时用 MVN 指定，比如 MVN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"。
set -euo pipefail

variant="${1:-ubuntu}"
[ $# -gt 0 ] && shift
classes=("$@")
if [ ${#classes[@]} -eq 0 ]; then
  classes=(com.paicli.policy.CommandSandboxLinuxExecutionTest com.paicli.policy.CommandSandboxExecutionTest
           com.paicli.policy.LinuxBubblewrapTest com.paicli.policy.CommandSandboxTest)
fi

repo="$(cd "$(dirname "$0")/.." && pwd)"
mvn_cmd="${MVN:-mvn}"
m2="${HOME}/.m2/repository"
work="$(mktemp -d "${TMPDIR:-/tmp}/yagent-linux-sandbox-test.XXXXXX")"
trap 'rm -rf "${work}"' EXIT

case "${variant}" in
  ubuntu)
    cat > "${work}/Dockerfile" <<'EOF'
FROM eclipse-temurin:21-jdk
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends bubblewrap git procps \
 && rm -rf /var/lib/apt/lists/* \
 && (id -u ubuntu >/dev/null 2>&1 && usermod -l tester -d /home/tester -m ubuntu || useradd -m -u 1000 tester)
EOF
    ;;
  debian11)
    # Debian 11 已过维护期，安全更新只剩 archive.debian.org；JDK 从 Temurin 镜像里拷
    cat > "${work}/Dockerfile" <<'EOF'
FROM eclipse-temurin:21-jdk AS jdk
FROM debian:bullseye
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:$PATH
RUN sed -i 's#http://deb.debian.org/debian-security#http://archive.debian.org/debian-security#' /etc/apt/sources.list /etc/apt/sources.list.d/* 2>/dev/null; \
    apt-get -o Acquire::Check-Valid-Until=false update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends bubblewrap git procps \
 && rm -rf /var/lib/apt/lists/* && useradd -m -u 1000 tester
EOF
    ;;
  *)
    echo "未知的环境：${variant}（可选 ubuntu、debian11）" >&2
    exit 2
    ;;
esac

image="yagent-sandbox-test:${variant}"
if ! docker image inspect "${image}" >/dev/null 2>&1; then
  echo "构建测试镜像 ${image} ..."
  docker build -q -t "${image}" "${work}" >/dev/null
fi

echo "编译并生成测试 classpath ..."
(cd "${repo}" && "${mvn_cmd}" -q test-compile dependency:build-classpath \
  -Dmdep.outputFile="${work}/cp.txt" -Dmdep.includeScope=test)

# 启动器的版本要和 classpath 上的 junit-platform-engine 一致，本地仓库里可能还有别的版本
platform_version="$(tr ':' '\n' < "${work}/cp.txt" | sed -n 's#.*/junit-platform-engine/\([^/]*\)/.*#\1#p' | head -1)"
launcher="${m2}/org/junit/platform/junit-platform-launcher/${platform_version}/junit-platform-launcher-${platform_version}.jar"
if [ -z "${platform_version}" ] || [ ! -f "${launcher}" ]; then
  echo "本地 Maven 仓库里没有 junit-platform-launcher ${platform_version}，先在本机跑一次 mvn test 让 surefire 把它下载下来" >&2
  exit 1
fi

cat > "${work}/RunTests.java" <<'EOF'
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import java.io.PrintWriter;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

public class RunTests {
    public static void main(String[] args) {
        LauncherDiscoveryRequestBuilder builder = LauncherDiscoveryRequestBuilder.request();
        for (String name : args) builder.selectors(selectClass(name));
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        TestExecutionListener printer = new TestExecutionListener() {
            @Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (id.isTest()) System.out.println("  " + result.getStatus() + "  " + id.getDisplayName()
                        + result.getThrowable().map(t -> "\n      " + t.toString().replace("\n", "\n      ")).orElse(""));
            }
            @Override public void executionSkipped(TestIdentifier id, String reason) {
                System.out.println("  SKIPPED  " + id.getDisplayName() + " — " + reason);
            }
        };
        LauncherFactory.create().execute(builder.build(), summary, printer);
        summary.getSummary().printTo(new PrintWriter(System.out, true));
        System.exit(summary.getSummary().getTotalFailureCount() == 0 ? 0 : 1);
    }
}
EOF

classpath="/work/classes:/work/test-classes:$(cat "${work}/cp.txt"):${launcher}"
docker run --rm --privileged --user tester \
  -v "${m2}:${m2}:ro" \
  -v "${repo}/target/classes:/work/classes:ro" \
  -v "${repo}/target/test-classes:/work/test-classes:ro" \
  -v "${work}:/harness:ro" \
  "${image}" \
  java -Djava.awt.headless=true -cp "${classpath}" /harness/RunTests.java "${classes[@]}"
