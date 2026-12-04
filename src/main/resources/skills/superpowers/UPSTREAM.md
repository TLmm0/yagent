# Superpowers upstream snapshot

- Source: https://github.com/obra/superpowers
- Version: 7.0.2
- Commit: 22f0b463e7a5e579904dd6211a520321035526f7
- Retrieved: 2026-11-10
- License: MIT; full notice in LICENSE.

SKILL.md is the yagent adapter. references/ contains unmodified Markdown
from the 11 selected upstream skill directories. Host-specific tool maps,
visual companion and executable helpers are not bundled. The adapter maps
execution, reviews and task tracking to capabilities actually available in
yagent. Implementer subagents, plugin hooks and visual servers are not enabled.

Update by retrieving a pinned upstream commit, reviewing changed workflows
against the adapter, copying the selected files and license, updating this
manifest and SkillBuiltinExtractor's file list and CURRENT_VERSION, then
running WorkflowSkillsTest and the Skill regression tests. Keep each reference
within SkillFiles.MAX_FILE_CHARS; split long files instead of widening limits.

## Original files (SHA-256)

- `skills/using-superpowers/SKILL.md`: `82c5c8866ad7f5dd4440ce66bd7806ba48a2f13771beae5cf112e53f08fe36ba`
- `skills/brainstorming/SKILL.md`: `2c9ca71f94886f9ca9f4aef055f7cafb3e1a9bdf3aeebf8f4cb547c69405d207`
- `skills/brainstorming/builder-check-prompt.md`: `36d51a4723d6f0a3ce5811a0ea3b3a8424f07533947e1355f5d8cb8cce40c55e`
- `skills/writing-plans/SKILL.md`: `a6c67c1900064347c2a329990dd3c555657c51c3ec53b259a08aa01a2c26139a`
- `skills/executing-plans/SKILL.md`: `deaf176fa179827e80f2ea3101db3ea90fdf562ebef340eba761e4687940f5f5`
- `skills/test-driven-development/SKILL.md`: `64b03fce4aee5a97a93160cea8111f3ba13a17b7c001db4bd5836d67fd10705d`
- `skills/test-driven-development/writing-good-tests.md`: `51471c853306ff92ca8bb41dcaea05f31c0e46b03651f8f3c99754b7172f4ae1`
- `skills/systematic-debugging/SKILL.md`: `51c6435d98c83c42c96ba7c35725a0b2c376cd487fb1a4e6bd0ddbe7e33ef202`
- `skills/systematic-debugging/condition-based-waiting.md`: `e89fec8400d6cd50f43407cec9fab50976ba4d55d0ec2eb51c0bd68036b54c26`
- `skills/systematic-debugging/defense-in-depth.md`: `1e175fb86fc357e58c6aebf5441e481e1b7868b4380c0456b63a17eefbd18ba7`
- `skills/systematic-debugging/root-cause-tracing.md`: `75b933b6a8c40bdb2031b10f21654395b56ec6ab6bc7b018c18d3fe57aeb7fb8`
- `skills/verification-before-completion/SKILL.md`: `2befe7fc55bcadaa3d97dd9e8efeb633d2561c0ebe74c5a8b17c4d9e7e4520b3`
- `skills/requesting-code-review/SKILL.md`: `2180e14a448e9410bec88e6646a2d1f0ce7fdd58de27388c1e052e929679d2bc`
- `skills/requesting-code-review/code-reviewer.md`: `82e370be6b3447523816286195571e4216ba56ba1ad6ad0e87862294c4c78dcb`
- `skills/receiving-code-review/SKILL.md`: `091df1629510af1b92fc4abd6f96732ebedb4cb2c0f3457e8f2740b0504a2438`
- `skills/using-git-worktrees/SKILL.md`: `8cfb86f121269e8f7f12361e6795c4f6738828340e28964c9229d365666c9edd`
- `skills/finishing-a-development-branch/SKILL.md`: `8db5a922b242dd4e1bf824cb91c13b3e8d8e8a86d6ceaf7f0774eb9cce909d65`
