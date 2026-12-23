package com.ezhou.adbconnect.net

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

private const val CONNECT_TIMEOUT_MS = 500

fun isListeningOnThisDevice(port: Int): Boolean =
    try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS) }
        true
    } catch (e: IOException) {
        false
    }
