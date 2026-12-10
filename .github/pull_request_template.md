## 变更内容

<!-- 简述改了什么 -->

## 关联 Issue

<!-- Closes #123 -->

## 验证方式

<!--
- 设备型号与固件：
- 做了哪些测试：
- 贴 logcat 片段（KWS_READY / WAKE_DISCRIM / MIC_FLOW / DoubaoService）：
-->

## 检查清单

- [ ] 没有提交任何密钥、令牌、签名密钥
- [ ] 没有提交真实内网地址（示例用 `192.168.1.x`）
- [ ] 没有提交 APK 成品、固件、解锁工具
- [ ] 修改了 shell 脚本时保持 **LF** 换行
- [ ] `python -m unittest discover tests -v` 通过
- [ ] 涉及依赖版本变更时已更新 `tools/fetch_kws.py` / `tools/build_runtime.py` 的 SHA256 校验值
- [ ] 涉及第三方组件时已更新 `THIRD_PARTY_NOTICES.md`
- [ ] 设备侧改动已在描述里说明实测次数与结果
