package com.privatevpn.app.vpn.krot

import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException

class KrotTcpConnectTest {
    private val address = InetSocketAddress("192.0.2.1", 443)
    private var time = 0L
    private var cancelled = false
    private var retries = 0
    private val attempts = mutableListOf<Int>()
    private val sockets = mutableListOf<Socket>()
    private var pending: Socket? = null

    private fun connect(resume: Boolean = false, action: () -> Unit): Socket =
        KrotTcpConnect.open(address, resume, { cancelled }, { pending = it }, { true }, {
            object : Socket() {
                override fun bind(bindpoint: SocketAddress?) = Unit
                override fun setTcpNoDelay(on: Boolean) = Unit
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    attempts += timeout
                    action()
                }
            }.also { sockets += it }
        }, { time }, onRetry = { retries++ })

    @Test fun timeoutRetriesWithFreshSocketWithinSharedBudget() {
        val socket = connect {
            if (attempts.size == 1) {
                time += 6250
                throw SocketTimeoutException()
            }
        }
        try {
            assertEquals(listOf(6000, 5750), attempts)
            assertEquals(1, retries)
            assertTrue(sockets[0].isClosed)
            assertSame(sockets[1], socket)
            assertSame(socket, pending)
        } finally { socket.close() }
    }

    @Test fun rejectedConnectionIsNotRetried() {
        assertThrows(ConnectException::class.java) { connect { throw ConnectException() } }
        assertEquals(1, attempts.size)
        assertTrue(sockets.single().isClosed)
        assertNull(pending)
    }

    @Test fun timeoutDuringResumeDoesNotStackAnotherRetry() {
        assertThrows(SocketTimeoutException::class.java) { connect(true) { throw SocketTimeoutException() } }
        assertEquals(listOf(12000), attempts)
        assertEquals(0, retries)
        assertNull(pending)
    }

    @Test fun cancellationAndBudgetExhaustionPreventReopening() {
        assertThrows(SocketTimeoutException::class.java) {
            connect { cancelled = true; throw SocketTimeoutException() }
        }
        assertEquals(1, attempts.size)
        cancelled = false
        assertThrows(SocketTimeoutException::class.java) {
            connect { time += 12001; throw SocketTimeoutException() }
        }
        assertEquals(2, attempts.size)
        assertEquals(0, retries)
        assertTrue(sockets.all { it.isClosed })
        assertNull(pending)
    }

    @Test fun twoTimeoutsReleaseEverySocket() {
        assertThrows(SocketTimeoutException::class.java) {
            connect { time += 6000; throw SocketTimeoutException() }
        }
        assertEquals(listOf(6000, 6000), attempts)
        assertTrue(sockets.all { it.isClosed })
        assertNull(pending)
    }
}
