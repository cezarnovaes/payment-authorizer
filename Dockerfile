# Images by digest: a tag can point to a different image tomorrow
FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# unzip makes the wrapper fetch the .zip, the file its checksum is for (without it, it fetches a .tar.gz)
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
# Dependencies first: they change rarely, so this layer is usually cached
RUN chmod +x mvnw && ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package \
    && java -Djarmode=tools -jar target/payment-authorizer-*.jar extract --layers --destination /layers --launcher

FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
LABEL org.opencontainers.image.source=https://github.com/cezarnovaes/payment-authorizer
# The base image is rebuilt only every few weeks; Alpine's fixes for OpenSSL and BusyBox come out sooner
RUN apk upgrade --no-cache
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
# A number, because Kubernetes cannot verify runAsNonRoot from a name. Nothing is written outside /tmp
USER 10001:10001
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
