FROM eclipse-temurin:21-jre-jammy

ENV TZ=Asia/Shanghai
RUN ln -snf /usr/share/zoneinfo/$TZ /etc/localtime && echo $TZ > /etc/timezone \
    && groupadd -r hive && useradd -r -g hive -d /app -s /sbin/nologin hive

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /app/uploads /app/logs \
    && chown -R hive:hive /app

ARG JAR_FILE=target/hive-*.jar
COPY --chown=hive:hive ${JAR_FILE} /app/app.jar

USER hive

EXPOSE 8090

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+UseG1GC", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-jar", "/app/app.jar"]
