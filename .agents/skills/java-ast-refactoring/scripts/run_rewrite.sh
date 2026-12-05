#!/bin/bash
# Copyright 2026 The Nomulus Authors. All Rights Reserved.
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

# Wrapper script to dynamically execute OpenRewrite without modifying build.gradle
set -euo pipefail

if [ $# -lt 1 ] || [ -z "$1" ]; then
  echo "Usage: $0 <path-to-rewrite.yml>"
  exit 1
fi

RECIPE_FILE=$(python3 -c 'import os, sys; print(os.path.realpath(sys.argv[1]))' "$1")
if [ ! -f "$RECIPE_FILE" ]; then
  echo "Error: Recipe file $RECIPE_FILE not found."
  exit 1
fi

# Extract the top-level recipe name from the YAML to activate it (portable awk).
RECIPE_NAME=$(awk '
  /^name:[[:space:]]*/ {
    sub(/^name:[[:space:]]*/, "")
    sub(/[[:space:]]*(#.*)?$/, "")
    gsub(/^["'\'']|["'\'']$/, "")
    print
    exit
  }
' "$RECIPE_FILE")

if [ -z "$RECIPE_NAME" ]; then
  echo "Error: Could not extract top-level 'name:' from $RECIPE_FILE"
  exit 1
fi

INIT_SCRIPT="rewrite-init.gradle"
CREATED_INIT=false
COPIED_RECIPE=false

cleanup() {
  if [[ "$CREATED_INIT" == true ]]; then
    rm -f "$INIT_SCRIPT"
  fi
  if [[ "$COPIED_RECIPE" == true ]]; then
    rm -f ./rewrite.yml
  fi
}
trap cleanup EXIT

cat << EOF > "$INIT_SCRIPT"
initscript {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.openrewrite.rewrite:org.openrewrite.rewrite.gradle.plugin:7.33.0")
    }
}

rootProject {
    apply plugin: org.openrewrite.gradle.RewritePlugin

    rewrite {
        activeRecipe("$RECIPE_NAME")
    }

    dependencies {
        rewrite("org.openrewrite.recipe:rewrite-testing-frameworks:2.14.0")
        rewrite("org.openrewrite.recipe:rewrite-migrate-java:2.11.0")
        rewrite("org.openrewrite.recipe:rewrite-spring:5.7.0")
    }
}

allprojects {
    apply plugin: org.openrewrite.gradle.RewritePlugin
}
EOF
CREATED_INIT=true

# OpenRewrite reads ./rewrite.yml from the workspace root. Copy the recipe there
# temporarily unless it already is that file (copying a file onto itself fails,
# and deleting it afterwards would destroy the user's recipe).
ROOT_RECIPE=$(python3 -c 'import os; print(os.path.realpath("rewrite.yml"))')
if [[ "$RECIPE_FILE" != "$ROOT_RECIPE" ]]; then
  cp "$RECIPE_FILE" ./rewrite.yml
  COPIED_RECIPE=true
fi

echo "Executing OpenRewrite recipe: $RECIPE_NAME"
./gradlew --init-script "$INIT_SCRIPT" rewriteRun --no-parallel --no-configuration-cache

echo "Running code formatters to fix Checkstyle line-length and import ordering..."
./gradlew spotlessApply javaIncrementalFormatApply
