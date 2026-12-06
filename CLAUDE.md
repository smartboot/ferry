本次任务必须严格遵循 Ferry 根目录 CLAUDE.md 中的 Feat 开发规范。

在开始编码之前：

1. 阅读 https://smartboot.tech/feat/llms.txt。
2. 阅读与本次任务相关的 Feat 官方教程。
3. 检查项目当前使用的 Feat 版本。
4. 检查 Ferry 中已有的正确实现。
5. 明确本次准备使用哪些 Feat API，以及这些 API 的依据。

特别注意：

- 不允许使用 Spring Boot 惯性编码。
- 不允许猜测 Feat API。
- 不允许使用未经验证的注解和方法。
- 优先使用 Feat 已有能力。
- 不要为了完成需求增加不必要的抽象。
- 不要通过反射或自行实现容器机制绕过 Feat。

先完成技术方案检查，再开始编码。

编码完成后，逐项检查 Feat 规范，并执行 Maven clean compile、必要的 package 和实际启动验证。

如果发现不符合 Feat 设计的代码，必须主动修正，而不是等我指出。