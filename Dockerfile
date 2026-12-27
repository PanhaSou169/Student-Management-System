# ---- build ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY Main.java ApiServer.java Core.java Features.java Json.java ProfileApi.java ./
COPY index.html styles.css config.js app.js features.js ./public/
RUN mvn -q -B package -DskipTests

# ---- run ----
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/app.jar app.jar
COPY --from=build /build/public ./public
ENV SMS_PUBLIC_DIR=/app/public
EXPOSE 8080
CMD ["java", "-Xmx300m", "-jar", "app.jar"]
