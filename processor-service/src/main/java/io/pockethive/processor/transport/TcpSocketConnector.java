package io.pockethive.processor.transport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import javax.net.ssl.SSLSocket;

/**
 * Responsibility: connect a socket and close it if setup fails before handing it to the caller.
 * Must not: select the trust policy, manage idle sockets, or send application data.
 * Contract: RESP-PROCESSOR-TCP-RUNTIME — docs/architecture/runtime-responsibilities.md#resp-processor-tcp-runtime.
 */
final class TcpSocketConnector {
  private TcpSocketConnector() {}

  static Socket connect(Socket socket, String host, int port, int timeout) throws IOException {
    try {
      socket.connect(new InetSocketAddress(host, port), timeout);
      if (socket instanceof SSLSocket tlsSocket) {
        tlsSocket.startHandshake();
      }
      return socket;
    } catch (IOException | RuntimeException failure) {
      closeAfterFailure(socket, failure);
      throw failure;
    }
  }

  static void closeAfterFailure(Socket socket, Exception failure) {
    try {
      socket.close();
    } catch (IOException closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }
}
