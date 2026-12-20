# Stage 1: Build (relies on installed mvn in base image; no mvnw)
FROM maven:3.9.12-amazoncorretto-21 AS build
WORKDIR /app

# Cache dependencies
COPY pom.xml .
RUN mvn dependency:go-offline -B

# Compile the service into an executable jar
COPY src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Runtime
FROM amazoncorretto:21-alpine
WORKDIR /app

# Copy the jar
COPY --from=build /app/target/*.jar app.jar

EXPOSE 8081 8091

ENTRYPOINT ["java", "-Duser.timezone=UTC", "-jar", "app.jar"]
