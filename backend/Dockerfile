FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /app

# Install Maven
RUN apt-get update && apt-get install -y maven && rm -rf /var/lib/apt/lists/*

COPY pom.xml ./
RUN mvn dependency:go-offline

COPY src ./src
RUN mvn clean package -DskipTests

FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
# Heap at 55% of the container: on a 512 MB host that leaves room for the JVM's own
# memory (classes, threads, JIT), so the process stays under the limit. Placed after
# JAVA_TOOL_OPTIONS on the command line, so it overrides any percentage set there.
# TieredStopAtLevel=1 (quick JIT only) and SerialGC start much faster on a fraction of a
# CPU, as on Render's free tier, and use less memory; peak throughput isn't needed here.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=55", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-jar", "app.jar"]
