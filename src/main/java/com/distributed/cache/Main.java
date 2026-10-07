package com.distributed.cache;

import com.distributed.cache.raft.RaftNode;
import com.distributed.cache.raft.api.CacheRESTServer;
import com.distributed.cache.raft.config.NodeConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main entry point for the Distributed Raft Cache.
 *
 * java -jar raft-cache.jar --config node1.yaml   (YAML config)
 * java -jar raft-cache.jar                       (NODE_ID / GRPC_PORT / HTTP_PORT / CLUSTER_MEMBERS env)
 */
public class Main {
    private static final Logger logger = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        logger.info("Starting Distributed Raft Cache...");

        try {
            NodeConfiguration config;
            if (args.length >= 2 && args[0].equals("--config")) {
                config = NodeConfiguration.load(args[1]);
            } else if (args.length == 0) {
                config = NodeConfiguration.fromEnv(System.getenv());
            } else {
                System.err.println("Usage: java -jar raft-cache.jar [--config <path-to-yaml>]");
                System.exit(1);
                return;
            }
            logger.info("Loaded configuration for {}: grpcPort={}, httpPort={}, peers={}",
                    config.getNodeId(), config.getRaftPort(), config.getHttpPort(), config.getPeerMap());

            RaftNode node = new RaftNode(config.getNodeId(), config.getRaftPort());
            node.configurePeers(config.getPeerMap());
            node.start();

            CacheRESTServer httpServer = null;
            if (config.getHttpPort() > 0) {
                httpServer = new CacheRESTServer(node, config.getHttpPort());
                httpServer.start();
            }

            logger.info("Node {} started successfully (gRPC on port {}, HTTP on port {})",
                    config.getNodeId(), config.getRaftPort(), config.getHttpPort());

            CacheRESTServer http = httpServer;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                logger.info("Shutting down node {}...", config.getNodeId());
                if (http != null) {
                    http.stop();
                }
                node.shutdown();
            }));

            // Keep the JVM running
            Thread.currentThread().join();

        } catch (Exception e) {
            logger.error("Failed to start node: {}", e.getMessage(), e);
            System.exit(1);
        }
    }
}
