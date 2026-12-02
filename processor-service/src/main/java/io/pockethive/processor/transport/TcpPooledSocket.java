package io.pockethive.processor.transport;

import java.net.Socket;
import java.util.Deque;

/**
 * Responsibility: identify a borrowed socket and the endpoint pool that issued it.
 * Must not: return or close the socket independently.
 * Contract: RESP-PROCESSOR-TCP-RUNTIME — docs/architecture/runtime-responsibilities.md#resp-processor-tcp-runtime.
 */
record TcpPooledSocket(String endpoint, Deque<Socket> owner, Socket socket) {}
