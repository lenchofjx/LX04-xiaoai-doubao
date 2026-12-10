# 安全策略

## 报告安全问题

如果你发现了安全漏洞，**请不要开公开 Issue**，也不要发 PR。
请通过 GitHub 的 [私有漏洞报告](https://github.com/lenchofjx/lx04-doubao-bridge/security/advisories/new) 私下提交，
或直接联系仓库所有者。

我们会在 7 天内给出初步回应。

## 本仓库涉及的安全敏感面

这个项目是「把语音助手接到自己家里的音箱上」，安全设计上有几条**明确的取舍**，
公开出来是为了让使用者知道自己承担了什么。

### 1. 局域网明文 TCP + 静态令牌

中转服务在 `18878` 端口上监听，协议是**自定义帧格式的明文 TCP**，
认证靠握手时的一次静态令牌比对（`secrets.token_hex(32)`）。

- **风险**：令牌一旦泄露（同局域网抓包、配置文件泄露），任何人都能连上你的中转，
  用你的豆包 Key 消耗额度，甚至听到你和孩子之间的对话内容。
- **为什么这样设计**：目标是让 NAS 盒子在弱网环境下能跑，帧格式要尽量省 CPU。
  它**不是**为公网暴露设计的。
- **缓解**：
  - 中转服务**只监听内网地址**，不要做端口转发、不要暴露到公网
  - `private/` 与 `.secrets/` 目录权限为 0600
  - 令牌由 `setup_relay.py` 本地随机生成，**不入仓库**
  - 如果确实需要跨网访问，请在前面套一层 WireGuard / Tailscale 之类的私有网络，
    不要直接开端口

### 2. 语音内容会离开设备

唤醒判定在本地，但**对话内容会发送到云端**（豆包实时语音服务）。

- 请自行评估是否符合你的隐私预期，尤其是涉及儿童的场景
- 本仓库**不记录、不留存**任何录音文件；但云端服务方的数据政策以其官方说明为准

### 3. 需要 root 的设备侧部署

`box/scripts/` 下的脚本会以 root 身份常驻，并写入 `/vendor`、读写 `/sdcard`。

- 脚本本身是明文 shell，请在使用前自行审阅
- 它们会调用 `am start-foreground-service`、`MiVpmClient`、写 `debug.*` 属性
- 只在你信任的设备上使用

### 4. APK 签名

构建脚本默认使用 debug keystore。**正式分发请务必换成自己的密钥**：

```bash
export APK_SIGNING_KEYSTORE=/path/to/your.keystore
export APK_SIGNING_PASSWORD_FILE=/path/to/password.txt
```

本仓库**不包含**任何签名密钥。

## 第三方组件

- 唤醒模型与运行时来自 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0），版本已固定并校验 SHA256
- 详细清单见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)

## 明确不提供的东西

本仓库**不包含**以下内容，也不会在任何分支或 Release 中提供：

- 任何 API Key、设备令牌、签名密钥
- 厂商固件镜像、bootloader 解锁工具、任何绕过设备安全机制的方法
- 真实用户音频、真实内网拓扑
