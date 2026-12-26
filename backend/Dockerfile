FROM eclipse-temurin:21-jdk@sha256:c861c938f5ca89b5f2c22ac53d1dc270a1b029bace4fbccb6aa7966d569656d0 AS build
WORKDIR /opt/gridiq
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
RUN --mount=type=cache,target=/root/.m2 chmod +x mvnw && ./mvnw -B -ntp package -DskipTests

FROM eclipse-temurin:21-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7
WORKDIR /opt/gridiq
# Apply Ubuntu security updates between base image releases. pebble, Ubuntu's service manager, is not an apt package, so
# those updates never reach it; GridIQ starts Java directly and does not use it.
RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
RUN groupadd --gid 10001 gridiq \
    && useradd --uid 10001 --gid gridiq --no-create-home gridiq
COPY --from=build /opt/gridiq/target/gridiq-*.jar app.jar
USER gridiq
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/gridiq/app.jar"]
