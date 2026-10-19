# gateway

所有第三方 API token 都放在公司 Vault（vault.internal.example）里，部署时由 sidecar 注入环境变量。
仓库和本地开发环境里都没有真实 token，本地联调用 mock 服务。
