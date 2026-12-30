package com.shilapi.xcertplay.airplay

import android.os.ParcelFileDescriptor
import android.system.Os
import java.net.Socket

/**
 * An iPhone that leaves Wi-Fi without closing its connection sends nothing more, and a plain read waits
 * forever. The kernel probes the idle peer instead, and fails the read once the peer stops answering.
 */
internal object ControlPeerLiveness {
    const val DEAD_PEER_MS = 15_000
    /** After ending every stream the phone normally closes the connection, or sets up again at once. */
    const val TEARDOWN_GRACE_MS = 5_000

    fun enable(socket: Socket): Boolean = runCatching {
        socket.keepAlive = true
        // Linux socket options have no public Android constants. The duplicate shares the same socket.
        ParcelFileDescriptor.fromSocket(socket).use { duplicate ->
            val fd = duplicate.fileDescriptor
            Os.setsockoptInt(fd, IPPROTO_TCP, TCP_KEEPIDLE, 5)
            Os.setsockoptInt(fd, IPPROTO_TCP, TCP_KEEPINTVL, 3)
            Os.setsockoptInt(fd, IPPROTO_TCP, TCP_KEEPCNT, 4)
            Os.setsockoptInt(fd, IPPROTO_TCP, TCP_USER_TIMEOUT, DEAD_PEER_MS)
        }
    }.isSuccess

    private const val IPPROTO_TCP = 6
    private const val TCP_KEEPIDLE = 4
    private const val TCP_KEEPINTVL = 5
    private const val TCP_KEEPCNT = 6
    private const val TCP_USER_TIMEOUT = 18
}
