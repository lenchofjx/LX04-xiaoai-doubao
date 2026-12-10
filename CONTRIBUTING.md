# 贡献指南

感谢你愿意参与这个项目。这个仓库涉及**硬件、厂商固件行为和云端服务**三个不稳定因素，
所以贡献之前请先读这一页，能省掉很多来回沟通。

## 提交之前

### 1. 绝不要提交密钥

以下内容**永远**不能进仓库：

- 豆包 / 云端语音 API Key（`.secrets/volc-api-key`）
- 设备令牌（`private/service-config.json` 里的 `token`）
- APK 签名密钥（`*.keystore` / `*.jks`）
- 你的真实内网 IP、音箱序列号、小米账号 cookie

`.gitignore` 已经覆盖了这些路径，但提交前请自己再 `git diff --cached` 看一眼。

如果你**不小心**提交过密钥，请立刻在 GitHub 上删除该文件并
[吊销该 Key](https://console.volcengine.com/)——仅删除文件是不够的，历史里还在。

### 2. 保持可复现

- 改唤醒词表 → 只动 `box/model/*.txt`，不要顺手改 Java
- 改依赖版本 → 必须同时更新 `tools/fetch_kws.py` / `tools/build_runtime.py` 里的 SHA256 校验值
- 改脚本 → 保持 **LF** 换行。Windows 上用 Python 写文件很容易变成 CRLF，
  而 `/system/bin/sh` 会直接起不来（表现为 init 服务反复 `restarting`）

### 3. 提交前跑一遍测试

```bash
python -m unittest discover tests -v
```

## 提交信息

用中文或英文都可以，格式建议：

```
<类型>: <简述>

<为什么改>
<怎么验证的>
```

类型用 `feat` / `fix` / `docs` / `refactor` / `test` / `chore`。

**特别欢迎附上 logcat 片段**。这个项目大部分问题的定位靠的是
`KWS_READY` / `WAKE_DISCRIM` / `MIC_FLOW` 这几行打点，
带上真实日志的 PR 会快很多。

## 提交硬件相关改动时请说明

如果你改到了设备侧（`box/`、`app/src/android/`），请在 PR 描述里写清：

1. 型号与固件版本（`getprop ro.product.model` / `getprop ro.build.version.incremental`）
2. 改动前后各测几次、结果如何
3. 是否引入了新的依赖或新的设备侧权限

不同型号的行为差异很大（尤其是 `mivpm` 与系统桌面），
在 LX04 上验证过的结论**不能**直接推广到其它型号。

## 提交文档改动

`docs/` 下的两份中文文档（改造总结报告、最终改造方案）是本项目最有价值的产出之一。
如果你复现了某个坑、或者发现了某个结论不准确，非常欢迎补充——**请附上实测证据**。

## 不要做的事

- 不要提交 APK 成品（体积大、含签名、无法审计）。请贴构建步骤
- 不要提交厂商固件、解锁工具或任何绕过设备安全机制的方法
- 不要把真实内网拓扑、账号信息写进文档
- 不要在没有实测的情况下宣称「已支持某型号」

## 联系方式

有拿不准的地方，先开 Issue 描述现象和期望，别直接改代码。

## 许可

提交即表示你同意你的贡献按 [MIT License](LICENSE) 授权。
如果你的改动引入了新的第三方依赖，请同步更新 `THIRD_PARTY_NOTICES.md`。
