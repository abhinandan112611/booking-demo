# ADDS on a cloud host (Render). Build: Maven + JDK 21. Run: JRE 21 only.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/booking-demo-1.0.jar app.jar
# Database settings come from environment variables set on the host, never from this file:
# ADDS_DB_URL, DB_USER, DB_PASSWORD (see README, "Run it on the cloud").
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
EXPOSE 8080
# The host tells the app which port to use in PORT; 8080 when it does not.
CMD ["sh", "-c", "exec java $JAVA_OPTS -Dserver.port=${PORT:-8080} -jar app.jar"]
