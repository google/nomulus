#!/bin/bash
# Copyright 2024 The Nomulus Authors. All Rights Reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

env=${1:-"alpha"}
cd /jetty-base
cp -rf webapps/console-${env}/. webapps/console/
cd webapps
# Remove all environment builds not used in the deployment
find . -maxdepth 1 -type d -name "console-*" -exec rm -rf {} +
cd /jetty-base
echo "Running ${env}"
PROFILER_ARGS=""
# Use the CONTAINER_NAME variable from Kubernetes YAML to set Cloud profiler args, enable it only in frontend and console.
case "${CONTAINER_NAME}" in
  "frontend"|"console")
  PROFILER_ARGS="-agentpath:/opt/cprof/profiler_java_agent.so=-cprof_service=${CONTAINER_NAME},-cprof_enable_heap_sampling=true"
esac
JVM_OPTS=(
    # Allocate bigger than default fraction of available memory to the
    # application, as it's running in a (single-purposed) container.
    -XX:InitialRAMPercentage=50.0
    -XX:MaxRAMPercentage=50.0
    # Disable HotSpot's C2 Base64 SIMD intrinsics indefinitely as
    # defense-in-depth for CVE-2026-114938 (JDK-8393212); Base64 throughput
    # impact in Nomulus is negligible.
    -XX:-UseBASE64Intrinsics
    # Disable server-side TLS session tickets so cached mTLS SslContexts always
    # perform full handshakes and preserve client intermediate cert chains.
    -Djdk.tls.server.enableSessionTicketExtension=false
    -Dgoogle.registry.environment="${env}"
    -Djava.util.logging.config.file=/logging.properties
)
if [[ "${TCP_SERVER_ENABLED}" == "true" ]]; then
  # Bound the JDK HttpServer serving the cluster-internal EPP /metrics endpoint (seconds).
  JVM_OPTS+=(
      -Dsun.net.httpserver.maxReqTime=5
      -Dsun.net.httpserver.maxRspTime=5
      -Djdk.httpserver.maxConnections=16
      -Dsun.net.httpserver.maxIdleConnections=4
  )
fi
java $PROFILER_ARGS "${JVM_OPTS[@]}" -jar /usr/local/jetty/start.jar
