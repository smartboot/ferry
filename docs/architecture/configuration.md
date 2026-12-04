# 配置模型

## 1. 配置原则

配置描述“如何接入和如何路由”，不直接暴露运行时对象。配置启动时加载、校验并构建不可变运行快照；M1 暂不承诺运行时热更新。

敏感凭证不应出现在日志、错误消息或诊断输出中。当前文件配置可用于开发和单机部署，后续管理面可提供安全的密钥存储，但不改变 Provider 与模型的职责边界。

## 2. 配置对象

### Service / Provider

Provider 表示一个具体上游接入实例，至少包含：

- `name`：配置内唯一标识；
- `protocol`：关联的 Provider Driver 标识，例如 `openai`；
- `base-url`：上游 API 根地址；
- `api-key` 或凭证引用；
- `timeout`：连接/读空闲/总时限需明确区分；
- `max-concurrency`：可选的实例并发上限。

Provider 不等于供应商品牌。同一个厂商可有多个 Provider 实例（不同凭证、地域或网络出口）；不同厂商也可复用同一个 OpenAI-compatible Driver。

### Model API

Model API 表示客户端调用入口，包含：

- `name`：配置标识；
- `protocol`：客户端入口协议；
- `base-path`：入口路径前缀；
- `models`：公开模型定义；
- 认证配置（M1 可选，后续应有明确默认安全策略）。

### Model Definition

模型定义包含公开模型名及一个或多个 Provider 候选。候选至少包含：

- `service`：引用已定义 Provider；
- `model`：上游真实模型名，省略时按约定沿用公开模型名；
- `weight`：路由算法需要的权重。

显式 fallback 可作为候选列表的补充，但必须避免重复候选，并明确尝试顺序和最大尝试次数。

## 3. 关系

```
Model API
  └── Model Definition（公开模型名）
        └── Route Candidate
              ├── Provider（连接配置）
              └── upstream model（上游模型名）

Provider
  └── Provider Driver（协议/鉴权适配能力）
```

客户端 API 协议与 Provider Driver 是两个独立维度。配置校验应分别验证入口协议和上游 Driver 是否存在、版本是否兼容。

## 4. 运行时快照

启动阶段依次执行：

1. 读取配置源；
2. 语法与字段校验；
3. 检查唯一性、引用完整性、URL、超时、权重和候选约束；
4. 解析 Driver 与插件依赖；
5. 创建 Provider Runtime 和连接池；
6. 构建模型路由快照；
7. 启动 HTTP 服务。

任一步失败都应给出可定位的配置错误并终止启动，不能静默忽略未知字段或留下半初始化的 Provider。

关闭时先停止接收新请求，再等待/取消在途请求，最后关闭 Provider HTTP Client 与插件资源。

## 5. 配置来源演进

- M1：YAML 文件；单进程内存快照。
- 后续：管理 API / 控制台可修改配置，先校验再整体替换运行快照。
- 更后续：外部配置存储或集群同步，仅在多实例需求明确时引入。

配置来源不应改变核心数据对象，也不应让每个请求读取 YAML 或访问数据库。

## 6. 插件配置

插件部署元数据与业务 Provider 配置分开：

- 插件元数据声明插件 ID、版本、API 兼容范围、扩展类型和配置 Schema 版本。
- Provider 配置通过 Driver ID 引用具体驱动。
- 插件自身配置必须有命名空间和 Schema 校验。
- 禁用或缺失必需插件时，引用它的 Provider/Model API 必须在启动阶段报错。
- 插件密钥通过受控凭证引用传递，不要求把秘密写入插件描述文件。
