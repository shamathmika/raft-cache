package com.distributed.cache.storage;

import com.distributed.cache.raft.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Handles persistence of the Raft log to disk.
 *
 * The log is stored as a simple append-only file with one JSON entry per line.
 * This allows for efficient appending and recovery on startup.
 */
public class LogPersistence {
    private static final Logger logger = LoggerFactory.getLogger(LogPersistence.class);

    private final Path logFilePath;
    private final Path dataDir;
    private BufferedWriter writer;

    /**
     * Create a new LogPersistence instance
     *
     * @param nodeId The ID of this node (used to create node-specific data directory)
     */
    public LogPersistence(String nodeId) {
        this.dataDir = Paths.get("data", "node-" + nodeId);
        this.logFilePath = dataDir.resolve("raft.log");

        try {
            // Create data directory if it doesn't exist
            Files.createDirectories(dataDir);
            logger.info("Log persistence initialized for node {} at {}", nodeId, logFilePath);

            // Open writer in append mode
            writer = new BufferedWriter(new FileWriter(logFilePath.toFile(), true));
        } catch (IOException e) {
            logger.error("Failed to initialize log persistence for node {}", nodeId, e);
            throw new RuntimeException("Failed to initialize log persistence", e);
        }
    }

    /**
     * Append a log entry to the persistent log file
     *
     * @param entry The log entry to append
     */
    public synchronized void appendEntry(LogEntry entry) {
        try {
            String json = entry.toJson();
            writer.write(json);
            writer.newLine();
            writer.flush(); // Ensure entry is written to disk immediately
            logger.debug("Appended log entry to disk: index={}, term={}", entry.getIndex(), entry.getTerm());
        } catch (IOException e) {
            logger.error("Failed to append log entry to disk: {}", entry, e);
            throw new RuntimeException("Failed to append log entry", e);
        }
    }

    /**
     * Load all log entries from disk
     *
     * @return List of all log entries, in order
     */
    public synchronized List<LogEntry> loadLog() {
        List<LogEntry> entries = new ArrayList<>();

        if (!Files.exists(logFilePath)) {
            logger.info("No existing log file found at {}", logFilePath);
            return entries;
        }

        try (BufferedReader reader = new BufferedReader(new FileReader(logFilePath.toFile()))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                try {
                    LogEntry entry = LogEntry.fromJson(line);
                    entries.add(entry);
                } catch (Exception e) {
                    logger.error("Failed to parse log entry at line {}: {}", lineNumber, line, e);
                    // Continue loading other entries
                }
            }
            logger.info("Loaded {} log entries from disk", entries.size());
        } catch (IOException e) {
            logger.error("Failed to load log from disk", e);
            throw new RuntimeException("Failed to load log", e);
        }

        return entries;
    }

    /**
     * Replace the log file with exactly the given entries.
     * Used when resolving log conflicts and after snapshot compaction.
     */
    public synchronized void rewrite(List<LogEntry> entries) {
        try {
            // Close current writer
            if (writer != null) {
                writer.close();
            }

            // Write the surviving entries to a temp file, then atomically swap it in
            Path tempFile = dataDir.resolve("raft.log.tmp");
            try (BufferedWriter tempWriter = new BufferedWriter(new FileWriter(tempFile.toFile()))) {
                for (LogEntry entry : entries) {
                    tempWriter.write(entry.toJson());
                    tempWriter.newLine();
                }
            }
            Files.move(tempFile, logFilePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            logger.info("Rewrote log file with {} entries", entries.size());

            // Reopen writer in append mode
            writer = new BufferedWriter(new FileWriter(logFilePath.toFile(), true));

        } catch (IOException e) {
            logger.error("Failed to rewrite log file", e);
            throw new RuntimeException("Failed to rewrite log", e);
        }
    }

    /**
     * Close the log file writer
     */
    public synchronized void close() {
        if (writer != null) {
            try {
                writer.close();
                logger.info("Closed log file");
            } catch (IOException e) {
                logger.error("Failed to close log file", e);
            }
        }
    }
}
