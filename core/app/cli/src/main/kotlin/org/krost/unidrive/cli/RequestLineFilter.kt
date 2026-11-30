package org.krost.unidrive.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.spi.FilterReply

/**
 * gkrost/unidrive-cli#37: the request and response lines of the `RequestId` logger (DEBUG) belong to requests.log
 * alone. Its WARN lines (request abandoned, failed or slow response) are engine events and stay in every other log.
 * An appender of the engine log carries this filter: it denies a RequestId event below WARN.
 */
class RequestLineFilter : Filter<ILoggingEvent>() {
    override fun decide(event: ILoggingEvent): FilterReply =
        if (event.loggerName == LOGGER && !event.level.isGreaterOrEqual(Level.WARN)) FilterReply.DENY else FilterReply.NEUTRAL

    companion object {
        const val LOGGER = "org.krost.unidrive.http.RequestId"
    }
}
