#!/usr/bin/env python3
#  -*- coding: UTF-8 -*-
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

import argparse
import http.client
import sys
from pathlib import Path
from urllib.parse import urlencode


def publish(args, data_id, content):
    fields = {'group': args.group, 'tenant': args.tenant, 'dataId': data_id, 'content': content}
    if args.username and args.password:
        fields.update(username=args.username, password=args.password)
    if args.data_id:
        fields['type'] = 'properties'

    conn = http.client.HTTPConnection(args.host, args.port, timeout=30)
    try:
        conn.request('POST', '/nacos/v1/cs/configs', body=urlencode(fields),
                     headers={'Content-Type': 'application/x-www-form-urlencoded'})
        response = conn.getresponse()
        success = response.status == 200 and response.read().strip() == b'true'
    finally:
        conn.close()
    print(data_id, 'success' if success else 'failed')
    return success


def main():
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--help', action='help')
    parser.add_argument('-h', dest='host', default='127.0.0.1')
    parser.add_argument('-p', dest='port', type=int, default=8848)
    parser.add_argument('-t', dest='tenant', default='')
    parser.add_argument('-g', dest='group', default='SEATA_GROUP')
    parser.add_argument('-u', dest='username', default='')
    parser.add_argument('-w', dest='password', default='')
    parser.add_argument('-d', dest='data_id', help='Publish config.txt as a single properties file')
    args = parser.parse_args()
    if args.data_id is not None and not args.data_id.strip():
        parser.error('Data ID cannot be empty')

    path = Path(__file__).resolve().parent.parent / 'config.txt'
    with path.open(encoding='utf-8', newline='') as config:
        content = config.read()
    if not content.strip():
        parser.error('Empty config.txt')
    if args.data_id:
        return publish(args, args.data_id, content)

    success = True
    for line in content.splitlines():
        key, _, value = line.partition('=')
        key = key.strip()
        value = value.lstrip()
        if not key or key.startswith(('#', '!')) or not value:
            continue
        if not publish(args, key, value):
            success = False
    return success


if __name__ == '__main__':
    try:
        sys.exit(0 if main() else 1)
    except (OSError, http.client.HTTPException) as error:
        sys.exit(f'Failed to publish Nacos configuration: {error}')
