package care.freed.integration.internal

import care.freed.integration.WebLogger
import care.freed.integration.data._
import com.google.inject.name.Names
import com.google.inject.{Inject, Injector, Key, Singleton}
import okhttp3._
import okio.Buffer

import java.util.concurrent.TimeUnit
import scala.collection.JavaConverters.mapAsJavaMapConverter
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

private[integration] class WebClient(logger: WebLogger, connectionParams: ConnectionParams, clientName: String, ec: ExecutionContext) {
  private val webClient = new OkHttpClient.Builder()
    .readTimeout(connectionParams.readTimeout, TimeUnit.SECONDS)
    .writeTimeout(connectionParams.writeTimeout, TimeUnit.SECONDS)
    .connectTimeout(connectionParams.connectionTimeout, TimeUnit.SECONDS)
    .build()

  implicit val executionContext: ExecutionContext = ec // Added here to prevent the need for passing the ec everywhere

  private val JSON = MediaType.get("application/json")
  def get(simpleName: String, url: String, headerMap: Map[String, String]): Future[NetworkResponse[String]] = {
    val headers = Headers.of(headerMap.asJava)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .get()
      .build()

    val enqueuedAt = System.nanoTime()
    Future(executeRequest(request, simpleName, None, Some(enqueuedAt)))
  }

  def getSync(simpleName: String, url: String, headerMap: Map[String, String]): NetworkResponse[String] = {
    val headers = Headers.of(headerMap.asJava)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .get()
      .build()

    executeRequest(request, simpleName, None)
  }

  def post(simpleName: String, url: String, requestData: RequestData, headerMap: Map[String, String]): Future[NetworkResponse[String]] = {
    val headers = Headers.of(headerMap.asJava)

    val requestBodyString = requestData.toJson
    val requestBody = RequestBody.create(JSON, requestBodyString)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .post(requestBody)
      .build()

    val enqueuedAt = System.nanoTime()
    Future(executeRequest(request, simpleName, requestData.cid, Some(enqueuedAt)))
  }

  def postSync(simpleName: String, url: String, requestData: RequestData, headerMap: Map[String, String]): NetworkResponse[String] = {
    val headers = Headers.of(headerMap.asJava)

    val requestBodyString = requestData.toJson
    val requestBody = RequestBody.create(JSON, requestBodyString)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .post(requestBody)
      .build()

    executeRequest(request, simpleName, requestData.cid)
  }

  def patch(simpleName: String, url: String, requestData: RequestData, headerMap: Map[String, String]): Future[NetworkResponse[String]] = {
    val headers = Headers.of(headerMap.asJava)

    val requestBodyString = requestData.toJson
    val requestBody = RequestBody.create(JSON, requestBodyString)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .patch(requestBody)
      .build()

    val enqueuedAt = System.nanoTime()
    Future(executeRequest(request, simpleName, requestData.cid, Some(enqueuedAt)))
  }

  def patchSync(simpleName: String, url: String, requestData: RequestData, headerMap: Map[String, String]): NetworkResponse[String] = {
    val headers = Headers.of(headerMap.asJava)

    val requestBodyString = requestData.toJson
    val requestBody = RequestBody.create(JSON, requestBodyString)
    val request = new Request.Builder()
      .url(url)
      .headers(headers)
      .patch(requestBody)
      .build()

    executeRequest(request, simpleName, requestData.cid)
  }

  /**
   * @param enqueuedAtNanos `System.nanoTime()` at submission to the thread pool, for async calls only. Lets telemetry
   *                        report how long the request waited for a thread.
   */
  private def executeRequest(request: Request, simpleName: String, cid: Option[String], enqueuedAtNanos: Option[Long] = None): NetworkResponse[String] = {
    val maybeRequestBodyString = Option(request.body()).map(requestBodyToString)
    val loggerReference = logger.logNetworkCallStart(clientName, simpleName, request.url().toString, maybeRequestBodyString, cid)
    val requestBytes = Option(request.body()).map(body => Try(body.contentLength()).getOrElse(-1L))
    val networkResponse = Telemetry.observe(clientName, simpleName, cid, enqueuedAtNanos, requestBytes) { observation =>
      Try(webClient.newCall(request).execute()) match {
        case Failure(exception) =>
          NetworkError(exception)
        case Success(response) =>
          observation.responseBytes = Option(response.body()).map(_.contentLength()).getOrElse(-1L)
          val ret = processResponse(response)
          // The content length might be zero for chunked or compressed response, so fall back to counting bytes in body
          if (observation.responseBytes < 0) {
            observation.responseBytes = ret match {
              case NetworkSuccess(body, _) => body.length.toLong
              case ApiError(_, message) => Option(message).map(_.length.toLong).getOrElse(-1L)
              case _ => -1L
            }
          }
          response.close()
          ret
      }
    }
    logger.logNetworkCallEnd(networkResponse, loggerReference)
    networkResponse
  }

  private def requestBodyToString(requestBody: RequestBody): String = {
    try {
      val buffer = new Buffer()
      requestBody.writeTo(buffer)
      buffer.readUtf8()
    } catch {
      case _: Throwable =>
        ""
    }
  }

  def processResponse(response: Response): NetworkResponse[String] = {
    val responseBody = response.body().string()
    if (!response.isSuccessful) {
      return ApiError(code = response.code(), message = responseBody)
    }

    // If the response body is empty, or not returned at all, then return an empty json. This is a hack for now
    // because jackson is unable to handle empty strings, so this will allow it to serialise the string
    val sanitisedResponseBody = if (responseBody == null || responseBody.isEmpty) {
      "{}"
    } else {
      responseBody
    }
    NetworkSuccess(sanitisedResponseBody, code = response.code())
  }
}

@Singleton
class WebClientFactory @Inject()(injector: Injector, defaultLogger: WebLogger) {
  def create(connectionParams: ConnectionParams, clientName: String, ec: ExecutionContext): WebClient = {
    val bindingKey = Key.get(classOf[WebLogger], Names.named(clientName))

    val logger = Option(injector.getExistingBinding(bindingKey)) match {
      case Some(binding) => binding.getProvider.get()
      case None => defaultLogger
    }
    new WebClient(logger, connectionParams, clientName, ec)
  }
}