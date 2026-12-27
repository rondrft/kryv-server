# Fixed by digest. docs/deployment.md says how to update them.
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS build
WORKDIR /build
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/main/ src/main/
# The tests need a database and run before, with ./mvnw verify.
RUN sh mvnw -B -ntp -Dmaven.test.skip=true -Dspotbugs.skip=true package \
    && java -Djarmode=tools -jar target/kryv-server-*.jar extract --layers --launcher --destination layers

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS java

# Only Java is copied from the one above. It is made less often than this one, and has programs that the server
# never uses, so it is the one that collects known vulnerabilities.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
COPY --from=java /opt/java/openjdk/ /opt/java/
ENV PATH=/opt/java/bin:/usr/sbin:/usr/bin:/sbin:/bin
RUN addgroup -S -g 10001 kryv && adduser -S -D -H -u 10001 -G kryv kryv
WORKDIR /app
COPY --from=build /build/layers/dependencies/ ./
COPY --from=build /build/layers/spring-boot-loader/ ./
COPY --from=build /build/layers/snapshot-dependencies/ ./
COPY --from=build /build/layers/application/ ./
# The number, so that an orchestrator can check that it is not root.
USER 10001:10001
# The proxy is in another container, so it cannot listen only on its own address.
ENV KRYV_BIND=0.0.0.0 KRYV_LOG_FORMAT=logstash KRYV_ENV_FILE=none
EXPOSE 8080
# Everything it writes goes to /tmp, which is the only folder that has to accept it.
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=3 \
    CMD wget -q -O /dev/null "http://127.0.0.1:${KRYV_PORT:-8080}/health/ready"
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", \
    "org.springframework.boot.loader.launch.JarLauncher"]
