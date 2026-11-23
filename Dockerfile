FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY src ./src
RUN mkdir /out && javac -d /out $(find src -name '*.java')

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
COPY --from=build /out /app
ENV PORT=8080
EXPOSE 8080
CMD ["java", "-cp", "/app", "imdtravel.Main"]
