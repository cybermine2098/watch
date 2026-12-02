package com.olive.controller.shared

/**
 * Wear Data Layer message paths between the watch and the phone hub. See docs/PROTOCOL.md.
 * Both apps must share the applicationId and signing key or the Data Layer drops every message.
 */
object HubPaths {
    /** Capability the phone app advertises (mobile/src/main/res/values/wear.xml); the watch sends to that node. */
    const val CAPABILITY_HUB = "olive_hub"

    /** Capability the watch app advertises (wear/src/main/res/values/wear.xml); the phone pushes /state to it. */
    const val CAPABILITY_WATCH = "olive_watch"

    // watch -> phone
    const val TILT = "/tilt"
    const val STREAM = "/stream"
    const val HR = "/hr"
    const val CROWN = "/crown"
    const val CAL = "/cal"
    /** Watch app opened: asks the phone to push its current /state. Empty payload. */
    const val HELLO = "/hello"

    // phone -> watch
    const val STATE = "/state"
    const val STOP = "/stop"
}
