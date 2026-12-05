FROM launcher.gcr.io/google/ubuntu2404
ENV DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        openjdk-25-jre-headless \
    && rm -rf /var/lib/apt/lists/*

ADD build/libs/proxy_server.jar .
# Disable C2 Base64 SIMD intrinsics as defense-in-depth for CVE-2026-114938
# (JDK-8393212), and disable server-side TLS session tickets so cached mTLS
# SslContexts never resume without full client certificate chains.
ENTRYPOINT ["java", "-XX:-UseBASE64Intrinsics", "-Djdk.tls.server.enableSessionTicketExtension=false", "-jar", "proxy_server.jar"]
EXPOSE 30000 30002 30012
