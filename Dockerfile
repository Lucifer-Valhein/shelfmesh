FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /workspace
COPY . .
RUN mvn -B -DskipTests package

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=build /workspace/shelfmesh-server/target/quarkus-app/lib/ /app/lib/
COPY --from=build /workspace/shelfmesh-server/target/quarkus-app/*.jar /app/
COPY --from=build /workspace/shelfmesh-server/target/quarkus-app/app/ /app/app/
COPY --from=build /workspace/shelfmesh-server/target/quarkus-app/quarkus/ /app/quarkus/
EXPOSE 8080
ENTRYPOINT ["java", "-XX:+UseCompactObjectHeaders", "-jar", "/app/quarkus-run.jar"]
