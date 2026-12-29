FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
ENTRYPOINT ["java", "-cp", "/app/app.jar:/app/runtime/*", "inkgarnet.MainKt"]
