ARG MAVEN_IMAGE=maven:3.9.11-eclipse-temurin-17
FROM ${MAVEN_IMAGE}

# 只用受控 POM 预热编译插件、Surefire 与 JUnit provider。
WORKDIR /opt/codeguard/seed
COPY pom.xml .
COPY src src
RUN mvn -B -ntp -Dmaven.repo.local=/opt/codeguard/m2 test

COPY settings.xml /opt/codeguard/settings.xml
COPY run-tests.sh /opt/codeguard/run-tests.sh
RUN sed -i 's/\r$//' /opt/codeguard/run-tests.sh && chmod 755 /opt/codeguard/run-tests.sh \
    && mkdir -p /work && chown 1000:1000 /work
ENV HOME=/work MAVEN_CONFIG=/work/m2
WORKDIR /work
USER 1000:1000
ENTRYPOINT ["/opt/codeguard/run-tests.sh"]
