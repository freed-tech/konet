package care.freed.integration.internal

import com.google.common.util.concurrent.ThreadFactoryBuilder
import com.typesafe.config.{Config, ConfigFactory}

import java.io.File
import java.util.concurrent.{ExecutorService, LinkedBlockingQueue, ThreadPoolExecutor, TimeUnit}
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, ExecutionContextExecutorService}

private[integration] object HoconExecutionContextFactory {
  private val executionContextMap: TrieMap[String, ExecutionContextExecutorService] = TrieMap.empty
  private val executorMap: TrieMap[String, ThreadPoolExecutor] = TrieMap.empty

  /** Snapshot of every pool created so far, keyed by dispatcher path. Used for executor metrics. */
  def executors: Iterable[(String, ThreadPoolExecutor)] = executorMap.readOnlySnapshot()

  def create(dispatcherPath: String, fallbackPath: String = "common-client-dispatcher"): ExecutionContextExecutorService = {
    val config = ConfigFactory.parseFile(new File("conf/application.conf"))
    val targetPath = if (config.hasPath(dispatcherPath)) dispatcherPath else fallbackPath

    val dispatcherConfig = if (config.hasPath(targetPath)) {
      config.getConfig(targetPath)
    } else {
      ConfigFactory.empty()
    }

    // First sees if this execution context has already been created, else creates it, and saves it
    executionContextMap.getOrElseUpdate(targetPath, {
      val executor = createExecutorService(dispatcherConfig, targetPath)
      executorMap.put(targetPath, executor)
      ExecutionContext.fromExecutorService(executor)
    })
  }

  private def createExecutorService(config: Config, path: String): ThreadPoolExecutor = {
    val cores = Runtime.getRuntime.availableProcessors()

    val rawThreads = if (config.hasPath("fixed-pool-size")) {
      config.getInt("fixed-pool-size")
    } else if (config.hasPath("parallelism-factor")) {
      val factor = config.getDouble("parallelism-factor")
      math.round(cores * factor).toInt
    } else {
      cores
    }

    val minThreads = if (config.hasPath("min-threads")) config.getInt("min-threads") else 1
    val maxThreads = if (config.hasPath("max-threads")) config.getInt("max-threads") else Int.MaxValue

    val boundedThreads = math.max(minThreads, math.min(maxThreads, rawThreads))

    val nameFormat = s"$path-thread-pool-%d"
    val threadFactory = new ThreadFactoryBuilder().setNameFormat(nameFormat).build()

    new ThreadPoolExecutor(boundedThreads, boundedThreads, 60, TimeUnit.SECONDS, new LinkedBlockingQueue[Runnable](), threadFactory)
  }
}