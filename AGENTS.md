# Sift 开发约定

- 本地只做设计、代码编辑和静态检查。编译、测试打包、签名及发布由 Sift 仓库的 GitHub Actions 执行。本地不编译、不部署，不手动创建 Release 或上传安装包。
- overlay-translator 的 interpreter-v1 分支和 zhihu-plus-plus 仅供参考。保持 Sift 独立，不修改参考仓库，不复用其密钥或应用身份。
- 研究完成、返回或切换页面都不能自动改写正文。写入前检查用户授权范围和目标文章版本。
