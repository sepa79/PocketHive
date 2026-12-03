package io.pockethive.processor.transport;

import java.io.IOException;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Responsibility: lend sockets and close idle or returning sockets when their endpoint pool is retired.
 * Must not: select transport reuse policy, retry requests, or interpret responses.
 * Contract: RESP-PROCESSOR-TCP-RUNTIME — docs/architecture/runtime-responsibilities.md#resp-processor-tcp-runtime.
 */
public class TcpConnectionPool {
  private static final Logger logger = LoggerFactory.getLogger(TcpConnectionPool.class);
  private static final int POOL_SIZE = 4;
  // The same monitor protects the endpoint map and the queues it still owns.
  private final Map<String, Deque<Socket>> pools = new HashMap<>();
  private final boolean sslVerify;
  private final SocketFactory socketFactory;

  public TcpConnectionPool(boolean sslVerify) {
    this(sslVerify, SocketFactory.getDefault());
  }

  TcpConnectionPool(boolean sslVerify, SocketFactory socketFactory) {
    this.sslVerify = sslVerify;
    this.socketFactory = socketFactory;
  }

  TcpPooledSocket acquire(String host, int port, boolean useSsl, int timeout,
                          boolean keepAlive, boolean tcpNoDelay) throws Exception {
    String endpoint = (useSsl ? "tcps://" : "tcp://") + host + ":" + port;
    Deque<Socket> owner;
    Socket socket;
    synchronized (pools) {
      owner = pools.computeIfAbsent(endpoint, ignored -> new ArrayDeque<>(POOL_SIZE));
      socket = owner.poll();
    }

    try {
      if (socket == null || socket.isClosed() || !socket.isConnected()) {
        closeQuietly(socket);
        socket = null;
        socket = useSsl ? createSslSocket(host, port, timeout)
            : TcpSocketConnector.connect(socketFactory.createSocket(), host, port, timeout);
      }
      configure(socket, timeout, keepAlive, tcpNoDelay);
      return new TcpPooledSocket(endpoint, owner, socket);
    } catch (Exception failure) {
      if (socket != null) {
        TcpSocketConnector.closeAfterFailure(socket, failure);
      }
      evict(endpoint, owner);
      throw failure;
    }
  }

  void release(TcpPooledSocket borrowed) {
    Socket socket = borrowed.socket();
    if (socket.isClosed()) {
      return;
    }
    synchronized (pools) {
      Deque<Socket> owner = borrowed.owner();
      if (pools.get(borrowed.endpoint()) == owner && owner.size() < POOL_SIZE) {
        owner.add(socket);
        return;
      }
    }
    closeQuietly(socket);
  }

  void discard(TcpPooledSocket borrowed, Exception failure) {
    TcpSocketConnector.closeAfterFailure(borrowed.socket(), failure);
    evict(borrowed.endpoint(), borrowed.owner());
  }

  void closeAll() {
    List<Deque<Socket>> idlePools;
    synchronized (pools) {
      idlePools = List.copyOf(pools.values());
      pools.clear();
    }
    idlePools.forEach(idle -> idle.forEach(TcpConnectionPool::closeQuietly));
  }

  private void evict(String endpoint, Deque<Socket> owner) {
    synchronized (pools) {
      if (pools.get(endpoint) != owner) {
        return;
      }
      pools.remove(endpoint);
    }
    owner.forEach(TcpConnectionPool::closeQuietly);
  }

  private static void closeQuietly(Socket socket) {
    if (socket == null || socket.isClosed()) {
      return;
    }
    try {
      socket.close();
    } catch (IOException failure) {
      logger.debug("Could not close TCP socket during pool cleanup", failure);
    }
  }

  private Socket createSslSocket(String host, int port, int timeout) throws Exception {
    SSLContext sslContext = SSLContext.getInstance("TLS");
    TrustManager[] trustManagers = sslVerify ? null : new TrustManager[]{
        new X509TrustManager() {
          public X509Certificate[] getAcceptedIssuers() { return null; }
          public void checkClientTrusted(X509Certificate[] certs, String authType) {}
          public void checkServerTrusted(X509Certificate[] certs, String authType) {}
        }
    };
    sslContext.init(null, trustManagers, new java.security.SecureRandom());
    return TcpSocketConnector.connect(sslContext.getSocketFactory().createSocket(), host, port, timeout);
  }

  private static void configure(Socket socket, int timeout, boolean keepAlive, boolean tcpNoDelay) throws IOException {
    socket.setSoTimeout(timeout);
    socket.setKeepAlive(keepAlive);
    socket.setTcpNoDelay(tcpNoDelay);
  }
}
