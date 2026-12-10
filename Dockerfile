
# ==========================================
# Stage 1: Build Spring Boot application
# ==========================================
FROM eclipse-temurin:17-jdk-jammy AS builder

WORKDIR /app

# Copy Maven wrapper and project configuration
COPY mvnw .
COPY .mvn .mvn
COPY pom.xml .

# Make Maven wrapper executable
RUN chmod +x mvnw

# Download dependencies first for better caching
RUN ./mvnw -B dependency:go-offline

# Copy application source
COPY src ./src

# Build executable Spring Boot JAR
RUN ./mvnw -B clean package -DskipTests

# ==========================================
# Stage 2: Run application
# ==========================================
FROM eclipse-temurin:17-jre-jammy

WORKDIR /app

# Create non-root user
RUN groupadd -r spring && useradd -r -g spring spring

# Copy executable JAR from builder
COPY --from=builder /app/target/*.jar app.jar

# Application port
EXPOSE 8080

# Run as non-root user
USER spring

# Start Spring Boot
ENTRYPOINT ["java", "-jar", "app.jar"]
