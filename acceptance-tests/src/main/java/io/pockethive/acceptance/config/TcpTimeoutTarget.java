package io.pockethive.acceptance.config;

/**
 * Responsibility: hold the explicit slow TCP mock selection for TCP result verification.
 * Must not: supply defaults or configure the mock server.
 * Contract: RESP-ACCEPTANCE-TARGET — docs/architecture/acceptance-tests.md#resp-acceptance-target.
 */
public record TcpTimeoutTarget(AcceptanceTarget lifecycle, String mappingId) {}
