package care.freed.integration.internal

import care.freed.integration.data._
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics._
import io.opentelemetry.api.trace.{Span, SpanKind, StatusCode, Tracer}
import io.opentelemetry.api.{GlobalOpenTelemetry, OpenTelemetry}
import io.opentelemetry.context.Scope

import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.function.Consumer
import java.util.logging.{Level, Logger}
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Vendor-neutral telemetry (metrics + traces) for konet, built on the OpenTelemetry *API* only.
 *
 * - With no SDK or agent present, every call is a no-op.
 * - With the Elastic APM Java agent attached, its OpenTelemetry bridge picks these up through
 *   `GlobalOpenTelemetry` and ships them to APM Server.
 * - With any other OTel SDK / agent (or an `OpenTelemetry` bound in Guice), they go wherever that is configured.
 *
 * Telemetry must never break a request: every public method swallows its own failures, including
 * `LinkageError`s that would result from an incompatible OTel API on the classpath.
 *
 * Metric attributes are deliberately low-cardinality (client, operation, outcome, error type, status code).
 * URLs and correlation ids are never used as metric attributes.
 */
private[integration] object Telemetry {
  val InstrumentationName = "care.freed.konet"

  // java.util.logging so konet needs no logging dependency. Goes to stderr by default, or into the app's logs if
  // JUL is bridged to SLF4J. Every line is prefixed [konet-telemetry] so it is easy to grep.
  private val log = Logger.getLogger("care.freed.integration.telemetry")
  private val firstRecordLogged = new AtomicBoolean(false)
  private val collectionLogged = new AtomicBoolean(false)
  private val failuresLogged = new AtomicInteger(0)
  private val MaxFailureLogs = 3

  /** Kill switch: -Dkonet.telemetry.enabled=false */
  private val enabled: Boolean =
    !sys.props.get("konet.telemetry.enabled").exists(_.trim.equalsIgnoreCase("false"))

  @volatile private var configured: Option[OpenTelemetry] = None

  /**
   * Use a specific OpenTelemetry instance (e.g. one bound in Guice) instead of `GlobalOpenTelemetry`.
   * Only effective if called before the first request, which `InjectorLoader` guarantees.
   */
  def configure(openTelemetry: OpenTelemetry): Unit = {
    configured = Some(openTelemetry)
  }

  /** Mutable handle passed to the instrumented block so it can report facts only it knows. */
  final class Observation {
    var responseBytes: Long = -1L
  }

  private final class Instruments(otel: OpenTelemetry) {
    val tracer: Tracer = otel.getTracer(InstrumentationName)
    private val meter: Meter = otel.getMeter(InstrumentationName)

    // Milliseconds: the default OTel histogram buckets are millisecond-oriented.
    val duration: DoubleHistogram = meter.histogramBuilder("konet.client.request.duration")
      .setUnit("ms")
      .setDescription("Wall time of one HTTP exchange (send, wait, read body). Excludes queue wait and JSON parsing.")
      .build()

    val requests: LongCounter = meter.counterBuilder("konet.client.requests")
      .setUnit("{request}")
      .setDescription("Completed HTTP exchanges by outcome. Counter equivalent of the duration histogram's count.")
      .build()

    val queueWait: DoubleHistogram = meter.histogramBuilder("konet.client.queue.wait")
      .setUnit("ms")
      .setDescription("Time an async request waited for a free thread in the client's pool.")
      .build()

    val requestSize: LongHistogram = meter.histogramBuilder("konet.client.request.size")
      .setUnit("By").ofLongs().build()

    val responseSize: LongHistogram = meter.histogramBuilder("konet.client.response.size")
      .setUnit("By").ofLongs().build()

    val inFlight: LongUpDownCounter = meter.upDownCounterBuilder("konet.client.requests.in_flight")
      .setUnit("{request}")
      .setDescription("HTTP exchanges currently executing.")
      .build()

    val deserializationFailures: LongCounter = meter.counterBuilder("konet.client.deserialization.failures")
      .setUnit("{failure}")
      .setDescription("2xx responses whose body could not be mapped to the expected type (vendor contract drift).")
      .build()

    // Executor pools: one series per dispatcher. Several clients can share a dispatcher.
    meter.gaugeBuilder("konet.executor.active").ofLongs().setUnit("{thread}")
      .setDescription("Threads currently running a task.")
      .buildWithCallback(executorCallback(_.getActiveCount.toLong))

    meter.gaugeBuilder("konet.executor.pool.size").ofLongs().setUnit("{thread}")
      .setDescription("Current number of threads in the pool.")
      .buildWithCallback(executorCallback(_.getPoolSize.toLong))

    meter.gaugeBuilder("konet.executor.queue.size").ofLongs().setUnit("{task}")
      .setDescription("Tasks waiting for a thread. The queue is unbounded, so backlog shows up here, not as rejections.")
      .buildWithCallback(executorCallback(_.getQueue.size().toLong))

    meter.counterBuilder("konet.executor.completed").setUnit("{task}")
      .setDescription("Total tasks completed by the pool.")
      .buildWithCallback(executorCallback(_.getCompletedTaskCount))
  }

  private def executorCallback(read: ThreadPoolExecutor => Long): Consumer[ObservableLongMeasurement] =
    (measurement: ObservableLongMeasurement) => {
      safely("executor gauge callback") {
        val pools = HoconExecutionContextFactory.executors
        if (collectionLogged.compareAndSet(false, true)) {
          log.info(s"[konet-telemetry] metric collection callback invoked for the first time (pools=${pools.size}). " +
            "This means the SDK or agent is reading konet's meter.")
        }
        pools.foreach { case (dispatcher, executor) =>
          measurement.record(read(executor), Attributes.builder().put("konet.dispatcher", dispatcher).build())
        }
      }
    }

  // Built once. If construction fails (e.g. incompatible OTel API), telemetry is switched off for the JVM's lifetime.
  private lazy val instruments: Option[Instruments] =
    if (!enabled) {
      log.info("[konet-telemetry] disabled via -Dkonet.telemetry.enabled=false")
      None
    } else {
      try {
        val (otel, source) = configured.map(o => (o, "bound-in-guice")).getOrElse((GlobalOpenTelemetry.get(), "GlobalOpenTelemetry"))
        val created = new Instruments(otel)
        logInitialised(otel, source, created)
        Some(created)
      } catch {
        case t: Throwable if isRecoverable(t) =>
          log.log(Level.WARNING, "[konet-telemetry] initialisation FAILED, telemetry is OFF for the life of this JVM", t)
          None
      }
    }

  private def logInitialised(otel: OpenTelemetry, source: String, inst: Instruments): Unit = {
    val apiJar = Try(classOf[OpenTelemetry].getProtectionDomain.getCodeSource.getLocation.toString).getOrElse("unknown")
    val apiVersion = Option(classOf[OpenTelemetry].getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("unknown")
    // Classes inside io.opentelemetry.api.* are the API's own no-op implementations: nothing is attached behind them.
    val noop = inst.duration.getClass.getName.startsWith("io.opentelemetry.api.")
    log.info(s"[konet-telemetry] initialised. source=$source apiVersion=$apiVersion apiJar=$apiJar " +
      s"otel=${otel.getClass.getName} meterProvider=${otel.getMeterProvider.getClass.getName} " +
      s"tracer=${inst.tracer.getClass.getName} histogram=${inst.duration.getClass.getName} " +
      s"counter=${inst.requests.getClass.getName} noop=$noop")
    if (noop) {
      log.warning("[konet-telemetry] instruments are the API's no-op implementations. No SDK or agent bridge is attached " +
        "to this OpenTelemetry instance, so metrics will not be exported.")
    }
  }

  private final case class Started(span: Span, scope: Scope, startNanos: Long, client: String, operation: String)

  /**
   * Runs one HTTP exchange inside a span and records its metrics.
   *
   * The span is made current for the duration of `exchange`, so that auto-instrumentation of OkHttp (for example in the
   * Elastic APM agent) nests its own HTTP span under it. The span carries the logical `konet.client` /
   * `konet.operation`, which the raw HTTP span does not know.
   *
   * @param enqueuedAtNanos `System.nanoTime()` taken when an async request was submitted; `None` for sync requests
   */
  def observe(clientName: String,
              simpleName: String,
              cid: Option[String],
              enqueuedAtNanos: Option[Long],
              requestBytes: Option[Long])
             (exchange: Observation => NetworkResponse[String]): NetworkResponse[String] = {
    val observation = new Observation
    val started = safely("start span and metrics")(instruments.flatMap(start(_, clientName, simpleName, cid, enqueuedAtNanos, requestBytes))).flatten
    var result: NetworkResponse[String] = null
    try {
      result = exchange(observation)
      result
    } finally {
      started.foreach(s => safely("finish span and metrics")(finish(s, observation, result)))
    }
  }

  def recordDeserializationFailure(clientName: String, simpleName: String): Unit = {
    safely("record deserialization failure") {
      instruments.foreach(_.deserializationFailures.add(1, operationAttributes(clientName, simpleName)))
    }
  }

  private def start(inst: Instruments,
                    clientName: String,
                    simpleName: String,
                    cid: Option[String],
                    enqueuedAtNanos: Option[Long],
                    requestBytes: Option[Long]): Option[Started] = {
    val now = System.nanoTime()
    enqueuedAtNanos.foreach(t => inst.queueWait.record(nanosToMillis(now - t), clientAttributes(clientName)))
    requestBytes.filter(_ >= 0).foreach(b => inst.requestSize.record(b, operationAttributes(clientName, simpleName)))

    val span = inst.tracer.spanBuilder(s"$clientName/$simpleName").setSpanKind(SpanKind.INTERNAL).startSpan()
    span.setAttribute("konet.client", clientName)
    span.setAttribute("konet.operation", simpleName)
    cid.foreach(c => span.setAttribute("konet.cid", c)) // traces and logs only, never metrics

    inst.inFlight.add(1, clientAttributes(clientName))
    // Last on purpose: once the span is current it must always be closed, which `finish` guarantees.
    val scope = span.makeCurrent()
    Some(Started(span, scope, now, clientName, simpleName))
  }

  private def finish(s: Started, observation: Observation, result: NetworkResponse[String]): Unit = {
    try {
      instruments.foreach { inst =>
        val (outcome, errorType, statusCode) = classify(result)

        val attrs = Attributes.builder()
          .put("konet.client", s.client)
          .put("konet.operation", s.operation)
          .put("konet.outcome", outcome)
        errorType.foreach(e => attrs.put("error.type", e))
        statusCode.foreach(c => attrs.put("http.response.status_code", c.toLong))
        val metricAttributes = attrs.build()
        val elapsedMs = nanosToMillis(System.nanoTime() - s.startNanos)
        inst.duration.record(elapsedMs, metricAttributes)
        inst.requests.add(1, metricAttributes)

        if (firstRecordLogged.compareAndSet(false, true)) {
          log.info(s"[konet-telemetry] first call recorded: client=${s.client} operation=${s.operation} " +
            f"outcome=$outcome durationMs=$elapsedMs%.1f")
        }

        if (observation.responseBytes >= 0) {
          inst.responseSize.record(observation.responseBytes, operationAttributes(s.client, s.operation))
        }

        s.span.setAttribute("konet.outcome", outcome)
        errorType.foreach(e => s.span.setAttribute("error.type", e))
        if (outcome != "success") {
          s.span.setStatus(StatusCode.ERROR)
        }
      }
    } finally {
      safely("decrement in-flight")(instruments.foreach(_.inFlight.add(-1, clientAttributes(s.client))))
      safely("close scope")(s.scope.close())
      safely("end span")(s.span.end())
    }
  }

  /** @return (outcome, error.type, http status code) */
  private def classify(result: NetworkResponse[String]): (String, Option[String], Option[Int]) = result match {
    case null => ("exception", Some("exception"), None) // the exchange threw; nothing was returned
    case NetworkSuccess(_, code) => ("success", None, Some(code))
    case ApiError(code, _) => ("api_error", Some(s"${code / 100}xx"), Some(code))
    case NetworkError(ex) => ("network_error", Some(networkErrorType(ex)), None)
    case DeserializationError(code, _, _) => ("deserialization_error", Some("deserialization"), Some(code))
    case AuthFailure(_) => ("auth_failure", Some("auth"), None)
  }

  private def networkErrorType(ex: Throwable): String = ex match {
    case _: java.net.SocketTimeoutException =>
      if (Option(ex.getMessage).exists(_.toLowerCase.contains("connect"))) "timeout_connect" else "timeout"
    case _: java.io.InterruptedIOException => "timeout"
    case _: java.net.UnknownHostException => "dns"
    case _: java.net.ConnectException => "connect"
    case _: javax.net.ssl.SSLException => "tls"
    case _ => "io"
  }

  private def clientAttributes(client: String): Attributes =
    Attributes.builder().put("konet.client", client).build()

  private def operationAttributes(client: String, operation: String): Attributes =
    Attributes.builder().put("konet.client", client).put("konet.operation", operation).build()

  private def nanosToMillis(nanos: Long): Double = nanos / 1e6

  private def isRecoverable(t: Throwable): Boolean = NonFatal(t) || t.isInstanceOf[LinkageError]

  /** Runs `f`, never throws. The first few failures are logged with a stack trace, then they are suppressed. */
  private def safely[A](what: String)(f: => A): Option[A] = {
    try {
      Some(f)
    } catch {
      case t: Throwable if isRecoverable(t) =>
        if (failuresLogged.incrementAndGet() <= MaxFailureLogs) {
          log.log(Level.WARNING, s"[konet-telemetry] $what failed (only the first $MaxFailureLogs failures are logged)", t)
        }
        None
    }
  }
}
