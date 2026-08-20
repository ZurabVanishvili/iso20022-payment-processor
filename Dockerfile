# Multi-stage so a stranger needs nothing but Docker. The build stage compiles from source;
# the runtime stage carries a JRE, the exploded application and a CDS archive.

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /build

# Dependency resolution is its own layer: it only re-runs when the pom changes, not when
# a source file does.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw && ./mvnw -B -q dependency:go-offline

COPY src/ src/
# Tests are the gate's job (./mvnw verify), not the image's. Running them here would need a
# Docker daemon inside the build, and would make `docker compose up` fail for a reason that
# has nothing to do with the image.
RUN ./mvnw -B -q clean package -DskipTests \
    && cp target/iso20022-payment-processor-*.jar app.jar


# Class Data Sharing. A training run starts the application, exits at context refresh, and
# writes an archive of the loaded classes; the runtime stage memory-maps it instead of
# parsing every class again. This is worth roughly a third of start-up time, which is what
# makes the "healthy in under 30 seconds" target reachable rather than aspirational.
#
# The training run deliberately excludes the datasource, JPA and Flyway autoconfiguration:
# there is no database at image-build time. Those classes are a small fraction of the
# archive, and the alternative - a live Postgres during `docker build` - is not a trade
# worth making.
FROM eclipse-temurin:21-jdk-alpine AS cds
WORKDIR /cds
COPY --from=build /build/app.jar app.jar

# The training run starts the real context, so it needs whatever the real context refuses to
# start without - which now includes a trust anchor bundle. This certificate is generated here,
# used for exactly one context refresh, and left behind in this stage: only application.jsa is
# copied forward. It never reaches the runtime image and could not be used to sign anything
# the running service would accept, because the running service reads the mounted bundle.
RUN keytool -genkeypair -alias cds-throwaway -keyalg RSA -keysize 2048 -validity 1 \
        -dname "CN=CDS-TRAINING-THROWAWAY-NOT-A-TRUST-ANCHOR" \
        -storetype PKCS12 -keystore /tmp/cds.p12 -storepass changeit -keypass changeit \
    && keytool -exportcert -rfc -alias cds-throwaway -keystore /tmp/cds.p12 \
        -storepass changeit -file /tmp/cds-anchors.pem

# The training run refreshes the REAL context - no autoconfiguration exclusions.
#
# Excluding DataSource/JPA/Flyway was the obvious approach and it is a trap: every new bean that
# depends on excluded infrastructure breaks the image build, with an error that looks nothing like
# its cause. (It broke the moment a @Repository needing a JdbcTemplate was added.)
#
# Instead the context starts completely and simply never connects to anything: Hikari is told not
# to fail on an unreachable database, Flyway is off, and Hibernate is given its dialect explicitly
# so it does not go looking for database metadata. Nothing here reaches the runtime image.
RUN java -Djarmode=tools -jar app.jar extract --destination extracted \
    && java -XX:ArchiveClassesAtExit=application.jsa \
            -Dspring.context.exit=onRefresh \
            -Diso20022.signature.trust-anchors-pem=file:/tmp/cds-anchors.pem \
            -Diso20022.pacs008.instructing-agent-bic=CDSTRAINXXX \
            -Dspring.datasource.url=jdbc:postgresql://cds-training-never-resolves:5432/none \
            -Dspring.datasource.hikari.initialization-fail-timeout=-1 \
            -Dspring.flyway.enabled=false \
            -Dspring.jpa.hibernate.ddl-auto=none \
            -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
            -Dspring.sql.init.mode=never \
            -jar extracted/app.jar


FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

RUN addgroup -S payments && adduser -S -G payments payments \
    && apk add --no-cache curl
USER payments

COPY --from=cds --chown=payments:payments /cds/extracted/ ./
COPY --from=cds --chown=payments:payments /cds/application.jsa ./application.jsa

EXPOSE 8080

# Container-aware heap sizing. Without this the JVM sizes against the host, not the cgroup
# limit, and the first real load test OOM-kills the container.
#
# -Xshare:auto, not -Xshare:on: a JVM or classpath change invalidates the archive, and the
# right response is to start a little slower, not to refuse to start at all.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:SharedArchiveFile=application.jsa -Xshare:auto"

HEALTHCHECK --interval=2s --timeout=3s --start-period=10s --retries=30 \
    CMD curl -fsS http://localhost:8080/actuator/health/readiness || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
