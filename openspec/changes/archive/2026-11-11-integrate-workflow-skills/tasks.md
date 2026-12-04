## 1. Workflow assets

- [x] 1.1 打包 OpenSpec / Superpowers 适配正文、官方参考文件、许可证与版本来源，校验资源完整性及读取预算
- [x] 1.2 更新内置解压清单和缓存版本，确认两个技能可被索引和加载

## 2. Runtime integration

- [x] 2.1 统一交互式、headless / Runtime API、微信入口的技能初始化，验证正文同一次 run 注入
- [x] 2.2 验证覆盖、禁用、工作区与缓冲隔离、缓存失败后的降级
- [x] 2.3 微信允许 load_skill，验证越界文件和未列入白名单的命令仍被拒绝

## 3. Delivery

- [x] 3.1 更新使用说明、AGENTS、项目记忆与路线图
- [x] 3.2 运行针对性测试、quick 回归并打包，检查 jar 中技能资源
- [x] 3.3 通过真实 OpenSpec CLI 严格校验并记录验证结果，准备归档
