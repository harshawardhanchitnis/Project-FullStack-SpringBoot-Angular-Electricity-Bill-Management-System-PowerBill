FROM eclipse-temurin:25-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec AS build
WORKDIR /opt/gridiq
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
RUN --mount=type=cache,target=/root/.m2 chmod +x mvnw && ./mvnw -B -ntp package -DskipTests

FROM eclipse-temurin:25-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c
WORKDIR /opt/gridiq
# Apply Ubuntu security updates between base image releases. pebble, Ubuntu's service manager, is not an apt package, so
# those updates never reach it; GridIQ starts Java directly and does not use it. curl is for the health check in
# docker-compose.yml: the Java 25 image no longer brings it.
RUN apt-get update && apt-get upgrade -y --no-install-recommends && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
RUN groupadd --gid 10001 gridiq \
    && useradd --uid 10001 --gid gridiq --no-create-home gridiq
COPY --from=build /opt/gridiq/target/gridiq-*.jar app.jar
USER gridiq
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/gridiq/app.jar"]
