FROM eclipse-temurin:21-jre-alpine

WORKDIR /app
RUN addgroup -S aionn && adduser -S aionn -G aionn
USER aionn
COPY build/libs/*.jar app.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]