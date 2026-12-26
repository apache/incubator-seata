#!/bin/sh
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

dataId=

while getopts ":h:p:g:t:u:w:d:" opt; do
  case "$opt" in
    h) host=$OPTARG ;;
    p) port=$OPTARG ;;
    g) group=$OPTARG ;;
    t) tenant=$OPTARG ;;
    u) username=$OPTARG ;;
    w) password=$OPTARG ;;
    d)
      case "$OPTARG" in
        *[![:space:]]*) dataId=$OPTARG ;;
        *) echo "Data ID cannot be empty" >&2; exit 1 ;;
      esac
      ;;
    *) echo "Usage: $0 [-h host] [-p port] [-g group] [-t tenant] [-u username] [-w password] [-d dataId]" >&2; exit 1 ;;
  esac
done
shift $((OPTIND - 1))
if [ "$#" -ne 0 ]; then
  echo "Unexpected positional argument" >&2
  exit 1
fi

host=${host:-localhost}
port=${port:-8848}
group=${group:-SEATA_GROUP}
tenant=${tenant:-}
username=${username:-}
password=${password:-}
config="$(dirname "$0")/../config.txt"
if [ ! -f "$config" ] || [ ! -r "$config" ] || ! grep -q '[^[:space:]]' "$config"; then
  echo "Missing or empty $config" >&2
  exit 1
fi

publish() {
  publishId=$1
  shift
  if response=$(curl -fsS --max-time 30 -w ':%{http_code}' "http://$host:$port/nacos/v1/cs/configs" \
      --data-urlencode "group=$group" --data-urlencode "tenant=$tenant" \
      --data-urlencode "username=$username" --data-urlencode "password=$password" \
      --data-urlencode "dataId=$publishId" "$@") && [ "$response" = "true:200" ]; then
    echo "Set $publishId successfully"
  else
    echo "Failed to set $publishId" >&2
    return 1
  fi
}

if [ -n "$dataId" ]; then
  publish "$dataId" --data-urlencode "content@$config" --data 'type=properties'
  exit $?
fi

failed=0
cr=$(printf '\r')
while IFS= read -r line || [ -n "$line" ]; do
  line=${line%"$cr"}
  key=$(printf '%s' "${line%%=*}" | tr -d '[:space:]')
  case "$key" in ''|'#'*|'!'*) continue ;; esac
  case "$line" in
    *=*)
      value=${line#*=}
      value=${value#"${value%%[![:space:]]*}"}
      publish "$key" --data-urlencode "content=$value" || failed=1
      ;;
  esac
done < "$config"
exit "$failed"
