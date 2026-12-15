# DAY 7 - Dockerfile for Spring Boot rag-api
# Multi-stage: build with Maven, run with JRE 21 (same as local Java 21)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q clean package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app

# ---- FONTS (fixes PDFBox fallback warnings) ----
# eclipse-temurin:21-jre is Debian slim with almost no fonts.
# PDFs reference Arial / Times New Roman / Courier but don't embed them,
# so PDFBox falls back to LiberationSans and logs a WARN for every PDF.
# Install:
#  - ttf-mscorefonts-installer = real Arial, Times New Roman, Courier New,
#    Verdana, Georgia, Trebuchet, Comic Sans, Impact, Webdings (what your PDFs ask for)
#  - fonts-liberation / liberation2 = metric-compatible Arial/Times/Courier fallback
#  - fonts-dejavu = DejaVu Sans / Serif / Mono (Java default fallback)
#  - fonts-noto-core = Noto Sans (Unicode coverage, Indian / CJK scripts)
#  - fonts-freefont-ttf = FreeSans / FreeSerif / FreeMono
#  - fontconfig = fc-cache so Java / PDFBox can find the new fonts
USER root
RUN apt-get update \
    && echo "ttf-mscorefonts-installer msttcorefonts/accepted-mscorefonts-eula select true" | debconf-set-selections \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        fontconfig \
        ttf-mscorefonts-installer \
        fonts-liberation \
        fonts-liberation2 \
        fonts-dejavu-core \
        fonts-dejavu-extra \
        fonts-noto-core \
        fonts-freefont-ttf \
    && fc-cache -f \
    && rm -rf /var/lib/apt/lists/* \
    && fc-list | head -20

COPY --from=build /app/target/*.jar app.jar
# UI is inside jar: src/main/resources/static/index.html
EXPOSE 8080
# Prod profile uses application-prod.properties
ENV SPRING_PROFILES_ACTIVE=prod
ENTRYPOINT ["java", "-jar", "app.jar"]
