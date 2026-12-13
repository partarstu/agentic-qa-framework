// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class LoggedMessages {
    private LoggedMessages() {
    }

    /** Runs the action and returns the formatted messages the logger of the given class wrote meanwhile, DEBUG level included. */
    public static List<String> loggedMessagesOf(Class<?> loggingClass, Runnable action) {
        return loggedMessagesOf(loggingClass.getName(), action);
    }

    /** Runs the action and returns the formatted messages the named logger and its descendants wrote meanwhile, DEBUG level included. */
    public static List<String> loggedMessagesOf(String loggerName, Runnable action) {
        return loggedEventsOf(loggerName, action).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** Runs the action and returns what the logger of the given class wrote meanwhile, each as its level, a space and its message. */
    public static List<String> loggedLinesOf(Class<?> loggingClass, Runnable action) {
        return loggedEventsOf(loggingClass.getName(), action).stream()
                .map(event -> "%s %s".formatted(event.getLevel(), event.getFormattedMessage()))
                .toList();
    }

    private static List<ILoggingEvent> loggedEventsOf(String loggerName, Runnable action) {
        var logger = (Logger) LoggerFactory.getLogger(loggerName);
        var appender = new ListAppender<ILoggingEvent>();
        var previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
        return List.copyOf(appender.list);
    }
}
