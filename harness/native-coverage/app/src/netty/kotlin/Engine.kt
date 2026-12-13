package com.example.coverage

import io.github.darkryh.katalyst.ktor.engine.netty.NettyServer
import io.netty.channel.epoll.Epoll
import io.netty.channel.kqueue.KQueue

val selectedEngine = NettyServer

/** Ktor picks the transport with the same checks. */
fun transport() = if (KQueue.isAvailable()) "kqueue" else if (Epoll.isAvailable()) "epoll" else "nio"
