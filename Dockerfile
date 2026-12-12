FROM eclipse-temurin:21-jre-alpine
# Pin the in-cluster Keycloak self-signed certificate (ADDS to the default cacerts; never trust-all).
# Keep the PEM in the image so KeycloakTrustAnchorLogger can report it at startup.
COPY cert/self-signed/finmates.cert /opt/finmates/finmates.cert
RUN keytool -importcert -noprompt -trustcacerts -alias finmates-keycloak -cacerts -storepass changeit -file /opt/finmates/finmates.cert
# ffmpeg: Admin › Files makes a browser-ready MP4 copy of shared videos (VideoPrep; picture copied, sound to AAC).
RUN apk add --no-cache ffmpeg
COPY target/fm-admin*.jar /opt/finmates/app.jar
ENTRYPOINT ["java", "-jar", "/opt/finmates/app.jar"]
