# syntax=docker/dockerfile:1
# Build stage: compiles the protos and the shaded jar
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -q -DskipTests package

# Runtime: one image for the Raft nodes and the batch jobs
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/target/raft-cache-1.0-SNAPSHOT.jar /app/raft-cache.jar
# data/ (Raft log, term/vote, snapshots) is resolved relative to /app; the
# StatefulSet mounts a PersistentVolumeClaim here.
VOLUME /app/data
EXPOSE 9090 8080
# Re-resolve peer DNS quickly: a restarted pod keeps its name but gets a new IP.
ENV JAVA_TOOL_OPTIONS="-Dnetworkaddress.cache.ttl=1 -Dsun.net.inetaddr.ttl=1 -XX:MaxRAMPercentage=70"
ENTRYPOINT ["java", "-jar", "/app/raft-cache.jar"]
