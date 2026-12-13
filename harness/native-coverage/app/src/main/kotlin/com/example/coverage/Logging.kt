package com.example.coverage

import ch.qos.logback.classic.pattern.ClassicConverter
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import java.io.File

// Application classes that only logback.xml names.

class ShoutConverter : ClassicConverter() {
    override fun convert(event: ILoggingEvent) = event.level.toString().lowercase() + "!"
}

class MarkerAppender : AppenderBase<ILoggingEvent>() {
    var target: String = ""
    override fun append(event: ILoggingEvent) = File(target).appendText(event.formattedMessage + "\n")
}
