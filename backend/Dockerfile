ARG CAYLEYWCS_BACKEND_PORT=20021

FROM node:22-bookworm-slim@sha256:e9f565d32859f0cbfb52125eafe8be39390f24dac302dc3cdf566e8ba3ab21ee AS javascript

FROM maven:3.9.11-eclipse-temurin-25 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

# Pin the JVM version and content digest so cached images cannot change
# the runtime selected for a deployment.
FROM eclipse-temurin:25.0.5_8-jre@sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0
ARG CAYLEYWCS_BACKEND_PORT=20021
ENV CAYLEYWCS_BACKEND_PORT=${CAYLEYWCS_BACKEND_PORT}
COPY --from=javascript /usr/local/bin/node /usr/local/bin/node
WORKDIR /app
COPY --from=build /workspace/target/cayleywcs-backend-0.1.0-SNAPSHOT.jar /app/app.jar
EXPOSE ${CAYLEYWCS_BACKEND_PORT}
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=3 CMD ["node", "-e", "fetch('http://127.0.0.1:' + (process.env.CAYLEYWCS_BACKEND_PORT || '20021') + '/health', {signal:AbortSignal.timeout(4000)}).then(async r => {const v=await r.json();process.exit(r.ok && v.isSuccess && v.data?.status === 'UP' ? 0 : 1)}).catch(() => process.exit(1))"]
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
