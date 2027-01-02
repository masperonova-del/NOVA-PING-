package com.novaping.app

import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardBackendLifecycleTest {
    private val tunnel = object : Tunnel {
        override fun getName(): String = "test-tunnel"
        override fun onStateChange(newState: Tunnel.State) = Unit
    }

    private class FakeBackend(
        var state: Tunnel.State = Tunnel.State.DOWN
    ) : WireGuardBackendPort {
        val calls = mutableListOf<String>()
        var upFailure: Exception? = null
        var stateQueryFailure: Exception? = null
        var downFailure: Exception? = null
        var downResult: Tunnel.State = Tunnel.State.DOWN

        override fun getState(tunnel: Tunnel): Tunnel.State {
            calls += "getState"
            stateQueryFailure?.let { throw it }
            return state
        }

        override fun setState(
            tunnel: Tunnel,
            state: Tunnel.State,
            config: Config?
        ): Tunnel.State {
            calls += "setState:$state"
            if (state == Tunnel.State.UP) {
                upFailure?.let { throw it }
                this.state = Tunnel.State.UP
                return Tunnel.State.UP
            }
            downFailure?.let { throw it }
            this.state = downResult
            return downResult
        }
    }

    @Test
    fun successfulStartDoesNotQueryOrRollback() {
        val backend = FakeBackend()
        val observed = mutableListOf<Tunnel.State>()

        val result = WireGuardBackendLifecycle.startWithRollback(
            backend, tunnel, null, observed::add
        )

        assertEquals(Tunnel.State.UP, result)
        assertEquals(listOf("setState:UP"), backend.calls)
        assertEquals(listOf(Tunnel.State.UP), observed)
    }

    @Test
    fun failedStartInToggleStateRequestsDownAndConfirmsIt() {
        val backend = FakeBackend(Tunnel.State.TOGGLE).apply {
            upFailure = IllegalStateException("UP request failed")
        }
        val observed = mutableListOf<Tunnel.State>()

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null, observed::add)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(listOf("setState:UP", "getState", "setState:DOWN"), backend.calls)
        assertEquals(listOf(Tunnel.State.TOGGLE, Tunnel.State.DOWN), observed)
        assertEquals(Tunnel.State.DOWN, backend.state)
        assertTrue(error!!.suppressed.isEmpty())
    }

    @Test
    fun failedStartInUpStateRequestsDown() {
        val backend = FakeBackend(Tunnel.State.UP).apply {
            upFailure = IllegalStateException("UP request failed")
        }

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(listOf("setState:UP", "getState", "setState:DOWN"), backend.calls)
        assertEquals(Tunnel.State.DOWN, backend.state)
    }

    @Test
    fun failedStartAlreadyDownDoesNotIssueRedundantDownRequest() {
        val backend = FakeBackend(Tunnel.State.DOWN).apply {
            upFailure = IllegalStateException("UP request failed")
        }

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(listOf("setState:UP", "getState"), backend.calls)
        assertEquals(Tunnel.State.DOWN, backend.state)
    }

    @Test
    fun stateQueryFailureIsSuppressedWithoutReplacingOriginalStartFailure() {
        val startFailure = IllegalStateException("original UP failure")
        val queryFailure = IllegalArgumentException("state query failed")
        val backend = FakeBackend().apply {
            upFailure = startFailure
            stateQueryFailure = queryFailure
        }

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null)
        }.exceptionOrNull()

        assertSame(startFailure, error)
        assertEquals(listOf(queryFailure), error!!.suppressed.toList())
        assertEquals(listOf("setState:UP", "getState"), backend.calls)
    }

    @Test
    fun rollbackExceptionIsSuppressedAndOriginalFailureRemainsPrimary() {
        val startFailure = IllegalStateException("original UP failure")
        val rollbackFailure = IllegalArgumentException("DOWN request failed")
        val backend = FakeBackend(Tunnel.State.TOGGLE).apply {
            upFailure = startFailure
            downFailure = rollbackFailure
        }

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null)
        }.exceptionOrNull()

        assertSame(startFailure, error)
        assertEquals(listOf(rollbackFailure), error!!.suppressed.toList())
        assertEquals(listOf("setState:UP", "getState", "setState:DOWN"), backend.calls)
    }

    @Test
    fun rollbackMustReturnConfirmedDown() {
        val startFailure = IllegalStateException("original UP failure")
        val backend = FakeBackend(Tunnel.State.TOGGLE).apply {
            upFailure = startFailure
            downResult = Tunnel.State.TOGGLE
        }

        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null)
        }.exceptionOrNull()

        assertSame(startFailure, error)
        assertEquals(1, error!!.suppressed.size)
        assertTrue(error.suppressed.single().message!!.contains("n'a pas confirmé l'arrêt"))
        assertEquals(Tunnel.State.TOGGLE, backend.state)
    }

    @Test
    fun nonUpReturnIsTreatedAsFailureAndRolledBack() {
        val backend = object : WireGuardBackendPort {
            val calls = mutableListOf<String>()
            override fun getState(tunnel: Tunnel): Tunnel.State {
                calls += "getState"
                return Tunnel.State.TOGGLE
            }
            override fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?): Tunnel.State {
                calls += "setState:$state"
                return if (state == Tunnel.State.UP) Tunnel.State.TOGGLE else Tunnel.State.DOWN
            }
        }

        val observed = mutableListOf<Tunnel.State>()
        val error = runCatching {
            WireGuardBackendLifecycle.startWithRollback(backend, tunnel, null, observed::add)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(listOf("setState:UP", "getState", "setState:DOWN"), backend.calls)
        assertEquals(listOf(Tunnel.State.TOGGLE, Tunnel.State.TOGGLE, Tunnel.State.DOWN), observed)
    }
}
