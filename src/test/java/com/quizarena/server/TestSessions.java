package com.quizarena.server;

/** Test-only factory for an in-memory ClientSession bound to a no-op SessionHost. */
public final class TestSessions {
    private TestSessions() {}

    public static ClientSession inMemory(String remote) {
        return new ClientSession(null, remote, new SessionHost() {
            @Override public void scheduleFlush(ClientSession session) {}
            @Override public void requestClose(ClientSession session, String reason) {}
        }, 64);
    }
}
