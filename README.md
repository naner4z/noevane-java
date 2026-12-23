# Noevane Java SDK

在 Java 应用里记录一次 Agent 任务中的模型用量、首响应时间、工具调用、上下文变化和父子关系。使用 JDK 11+，SDK 无第三方运行时依赖。

本仓库维护 Java SDK 和接入示例。SDK 可以独立写出 JSONL，或把事件发给同机的 [Noevane 采集器](https://github.com/naner4z/noevane)。持久化到数据库、跨机器汇总、指标计算和 CLI 查询由采集器仓库提供。业务应用无需持有数据库凭据。

## 第一次试用

在本仓库根目录，使用 JDK 11+ 和 Maven 3.9 运行以下命令。示例用固定数据模拟模型和工具，不需要模型密钥、Python 或采集服务。

```sh
mvn clean install
java -cp target/noevane-sdk-0.1.0.jar examples/Example.java --file run.jsonl
cat run.jsonl
```

[Example.java](examples/Example.java) 会写出 3 行事件。模型报告 720 个输入 token 和 26 个输出 token。500 个缓存读取 token 已包含在输入中。再次运行请换一个新文件名，SDK 不会覆盖或追加已有文件。

已安装 [Noevane CLI](https://github.com/naner4z/noevane#readme) 时，可在同一目录执行 `noevane inspect run.jsonl --details --json`。预期总量为 746 个 token，包含 1 次模型调用和 1 次工具调用。

## 接入应用

Maven 坐标为 `io.github.noevane:noevane-sdk:0.1.0`，Java 包名和模块名均为 `io.noevane.sdk`。

当前版本尚未发布到 Maven Central。在 SDK 源码目录运行 `mvn install`，然后在使用同一 Maven 本地仓库的应用中添加以下依赖。团队也可以把 JAR 和 POM 发布到自己的 Maven 仓库。

```xml
<dependency>
  <groupId>io.github.noevane</groupId>
  <artifactId>noevane-sdk</artifactId>
  <version>0.1.0</version>
</dependency>
```

一个应用进程共用一个 `Noevane` 客户端，进程退出时关闭。每个任务新建一个 Session。以一次调用为单位创建 Span，在成功、失败或取消时明确标记状态，离开作用域时上报。下面是包装业务方法的示意代码，模型请求和返回内容都留在应用内。

```java
import io.noevane.sdk.Noevane;

// client 由应用管理。runId 是本次业务任务的唯一 ID。
var run = client.session(runId, "invoice-agent");
try (var call = run.model("billing")) {
    try {
        var reply = model.generate(request);
        call.servedBy("internal", reply.model())
            .usage(reply.inputTokens(), reply.outputTokens())
            .ok();
        return reply;
    } catch (Exception error) {
        call.error();
        throw error;
    }
}
```

| 需要记录的内容 | 使用方法 |
|---|---|
| 任务轮次、子区间、排队时间 | `run.turn("review")`、`run.span("retrieval")`、`run.waitFor("queue")` |
| 工具调用 | `run.tool("lookupInvoice").parent(turn.id())`，用 `resultBytes(n)` 记录结果大小 |
| 首次响应 | 流式回调首次到达时调用 `firstEvent()`，首次得到可读内容时调用 `firstContent()` |
| Token 与费用 | `usage(input, output)`、`cache(read, write)`、`reasoning(tokens)`、`costUsd(amount)` |
| 上下文 | `call.context(used, limit)`，压缩时另开 `run.compression(before, after)` |
| 调用结果 | `ok()`、`error()`、`cancelled()`。可补充 `attempts(n)`、`finishReason(reason)`、`hasToolCall(flag)` |

缺失指标可省略。只知道一侧用量时单独使用 `inputTokens(n)` 或 `outputTokens(n)`。零代表已知值。缓存读写是输入的子集，推理是输出的子集。子项超过总量时舍弃矛盾的子项。未标记的状态记为未知。

## 选择发送方式

### 本机 HTTP

在业务机运行 `noevane serve` 或已部署的 [Noevane 节点](https://github.com/naner4z/noevane/blob/main/docs/servers.md)。应用中使用 `new Noevane()`，默认访问 `127.0.0.1:4319`。自定义端口可使用 `new Noevane(port)`。应用和接收端需共享回环网络，容器内尤其要注意这一点。

```sh
java -cp target/noevane-sdk-0.1.0.jar examples/Example.java 4319
```

复制程序打印的 `noevane trace` 命令，在采集服务使用的存储目录执行。多机模式在中心执行 `sudo /opt/noevane/hubctl trace <trace-id> --json`。示例应有两条父子关联。客户端发送前会检查服务标记，禁用代理和重定向。端口标记只用于识别服务，本机进程须可信。

### 本地文件

使用 `Noevane.toFile(Path.of("run.jsonl"))`。父目录需要提前建好，每个客户端独占一个新文件。支持 POSIX 权限时，创建的文件仅当前用户可读写。应用负责文件轮转、空间管理及清理。

需要持续采集时，可让 `noevane serve --watch-dir /srv/agent/events` 跟随同机的 JSONL 目录。文件和 HTTP 选择一条路径，避免把同一调用计算两次。

## Spring 和 OpenTelemetry

- [Spring 示例](examples/spring/src/main/java/SpringExample.java)使用 JDK 17+。将 `Noevane` 注册为 `@Bean(destroyMethod = "close")`，通过构造器注入业务服务。示例在 Spring 容器关闭后检查投递结果。
- [OpenTelemetry 示例](examples/otel/src/main/java/OtlpExample.java)直接使用 OpenTelemetry Java SDK，把 GenAI spans 导出到本机 `/v1/traces`。已有埋点的应用可以复用 Tracer 和 exporter。模型用量需要在 span 上明确记录，单独配置 exporter 不会生成这些计数。

两个示例均需本机采集器，先在本仓库根目录完成 `mvn install`。

```sh
mvn -f examples/spring/pom.xml compile exec:java -Dnoevane.port=4319
mvn -f examples/otel/pom.xml compile exec:java -Dexec.args=4319
```

## 跨服务关联

上游将 32 位非零小写十六进制 trace ID 传给 `client.session(runId, agent, traceId)`，例如使用 `UUID.randomUUID().toString().replace("-", "")`。在当前 Span 上读取 `traceparent()`，通过可信消息或请求头显式传递。下游使用 `client.sessionFromTraceparent(runId, agent, header)`。

仅接收有效的 W3C v00 标头。无效标头不会建立父子关系。SDK 不会自行修改网络请求。Session 可共享，每个 Span 应由单个执行流管理，异步任务完成时关闭。

## 可靠性和数据边界

- 事件关闭后进入后台队列，最多排队 512 条，每批最多 64 条。队列满、发送失败或客户端已关闭时计入 `dropped()`，业务线程不等待网络重试。HTTP 模式不会自动落盘。
- `flush(Duration.ofSeconds(3))` 等待此前入队的事件处理结束。返回 `true` 可能包含投递失败，需同时查看 `delivered()`、`pending()`、`dropped()`。`close()` 有等待上限，强制结束进程可能丢失尚未送达的事件。节点确认接收后由节点负责断网续传。
- 只提供结构化字段。标识符、模型名、工具名和短标签会进入文件或发往采集器。请勿放入提示词、回复、工具参数、异常内容、用户信息或密钥。内置过滤仅覆盖部分常见凭据格式。

## 测试与反馈

`mvn clean verify` 运行独立测试，只使用临时文件和本机测试端口。可选联调测试会启动已安装的 Noevane CLI，用临时目录比对文件与 HTTP 结果。

```sh
mvn -Dtest=ProtocolIT -Dnoevane.cli="$(command -v noevane)" test
```

参见[事件协议](https://github.com/naner4z/noevane/blob/main/docs/ingestion.md)和[指标口径](https://github.com/naner4z/noevane/blob/main/docs/metrics.md)。欢迎在 [Issues](https://github.com/naner4z/noevane-java/issues) 中提供 JDK 版本、接入方式、复现步骤和脱敏后的指标差异。请使用合成数据，避免上传业务日志。
