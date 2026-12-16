# syntax=docker/dockerfile:1
# Сборка обоих приложений. Цели: app (основное приложение с интерфейсом) и emulator (эмулятор внешней системы).

FROM node:22 AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
COPY app/pom.xml app/
COPY emulator/pom.xml emulator/
COPY e2e/pom.xml e2e/
COPY app/src/main app/src/main
COPY emulator/src/main emulator/src/main
# интерфейс входит в состав основного приложения как статические файлы
COPY --from=web /web/dist app/src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -pl app,emulator -am package -DskipTests

FROM eclipse-temurin:21-jre AS app
WORKDIR /opt/exchange
COPY --from=build /src/app/target/exchange-app-1.0.0.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

FROM eclipse-temurin:21-jre AS emulator
WORKDIR /opt/exchange
COPY --from=build /src/emulator/target/exchange-emulator-1.0.0.jar emulator.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "emulator.jar"]
