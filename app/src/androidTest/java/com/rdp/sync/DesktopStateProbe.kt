package com.rdp.sync

import org.json.JSONObject
import java.net.InetSocketAddress

/** Both disposable desktop handlers expose the same length-delimited GET /state. */
internal fun readDesktopState(
    port: Int,
    measurements: JSONObject,
    connectMs: Int = 2_000,
    readMs: Int = 2_000,
    maxBytes: Int = 256 * 1024,
): JSONObject {
    require(port == 8765 || port == 8768)
    val address = InetSocketAddress("10.0.2.2", port)
    val body = FixtureDesktopState.read(address, connectMs, readMs, maxBytes) {
        val key = "desktop_state_rereads"
        measurements.put(key, measurements.optInt(key) + 1)
    }
    return JSONObject(body)
}
