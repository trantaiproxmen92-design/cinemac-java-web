package com.cinemac.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class AppLogService {

    public record LogEntry(String time, String level, String tag, String message) {}

    private static final int MAX_ENTRIES = 300;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ConcurrentLinkedDeque<LogEntry> buffer = new ConcurrentLinkedDeque<>();
    private final CopyOnWriteArrayList<SseEmitter> subscribers = new CopyOnWriteArrayList<>();

    public void info(String tag, String message) {
        Logger log = LoggerFactory.getLogger("CineMac." + tag);
        log.info(message);
        append("INFO", tag, message);
    }

    public void warn(String tag, String message) {
        Logger log = LoggerFactory.getLogger("CineMac." + tag);
        log.warn(message);
        append("WARN", tag, message);
    }

    public void error(String tag, String message, Throwable t) {
        Logger log = LoggerFactory.getLogger("CineMac." + tag);
        if (t != null) {
            log.error(message, t);
            append("ERROR", tag, message + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
        } else {
            log.error(message);
            append("ERROR", tag, message);
        }
    }

    public List<LogEntry> getRecentLogs() {
        return new ArrayList<>(buffer);
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        subscribers.add(emitter);
        emitter.onCompletion(() -> subscribers.remove(emitter));
        emitter.onTimeout(() -> subscribers.remove(emitter));
        emitter.onError(e -> subscribers.remove(emitter));

        try {
            for (LogEntry entry : getRecentLogs()) {
                emitter.send(entry);
            }
        } catch (Exception e) {
            subscribers.remove(emitter);
            emitter.complete();
        }
        return emitter;
    }

    private void append(String level, String tag, String message) {
        LogEntry entry = new LogEntry(LocalTime.now().format(TIME_FMT), level, tag, message);
        buffer.addLast(entry);
        while (buffer.size() > MAX_ENTRIES) {
            buffer.pollFirst();
        }
        for (SseEmitter emitter : subscribers) {
            try {
                emitter.send(entry);
            } catch (Exception e) {
                subscribers.remove(emitter);
                emitter.complete();
            }
        }
    }
}
