package care.freed.integration

import care.freed.integration.internal.{Telemetry, WebClientRegistry}
import com.google.inject.{Inject, Injector, Key, Singleton}
import io.opentelemetry.api.OpenTelemetry

@Singleton
class InjectorLoader @Inject()(injector: Injector) {
  WebClientRegistry.setInjector(injector)

  // Optional: if the host app binds an OpenTelemetry instance, konet uses it. Otherwise it falls back to
  // GlobalOpenTelemetry, which is what an attached agent (e.g. Elastic APM) provides.
  Option(injector.getExistingBinding(Key.get(classOf[OpenTelemetry])))
    .foreach(binding => Telemetry.configure(binding.getProvider.get()))
}
