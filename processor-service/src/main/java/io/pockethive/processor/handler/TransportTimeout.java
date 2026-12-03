package io.pockethive.processor.handler;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeoutException;

/**
 * Responsibility: recognize connect, TLS handshake and read timeouts returned by the SUT transport.
 * Must not: classify request preparation, authentication or response processing failures.
 * Contract: RESP-PROCESSOR-EXECUTE — docs/architecture/runtime-responsibilities.md#resp-processor-execute.
 */
final class TransportTimeout {
  static final int NO_STATUS = -1;
  static final String ERROR_CODE = "timeout";

  private TransportTimeout() {
  }

  static boolean matches(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SocketTimeoutException
          || cause instanceof HttpTimeoutException
          || cause instanceof ConnectTimeoutException
          || cause instanceof SslHandshakeTimeoutException
          || cause instanceof TimeoutException) {
        return true;
      }
    }
    return false;
  }
}
