FROM eclipse-temurin:8-jre

WORKDIR /opt/ferry
COPY target/ferry.jar /opt/ferry/ferry.jar

ENV FERRY_CONFIG=/etc/ferry/ferry.yaml
USER 10001:10001
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/opt/ferry/ferry.jar"]
