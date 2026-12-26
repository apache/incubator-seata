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

import os
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs


class NacosHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        self.server.requests.append((self.path, parse_qs(body.decode(), keep_blank_values=True)))
        self.send_response(self.server.status)
        self.end_headers()
        self.wfile.write(self.server.reply)

    def log_message(self, *args):
        pass


class NacosConfigChecks:
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.config = self.root / 'config.txt'
        self.nacos = self.root / 'scripts with spaces'
        self.nacos.mkdir()
        shutil.copy(Path(__file__).with_name(self.command[1]), self.nacos)
        self.server = HTTPServer(('127.0.0.1', 0), NacosHandler)
        self.addCleanup(self.server.server_close)
        self.server.requests = []
        self.server.status = 200
        self.server.reply = b'true'
        thread = threading.Thread(target=self.server.serve_forever, args=(0.05,))
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(self.server.shutdown)

    def upload(self, *args, success=True):
        self.server.requests.clear()
        result = subprocess.run(
            [self.command[0], str(self.nacos / self.command[1]),
             '-h', '127.0.0.1', '-p', str(self.server.server_port),
             '-t', 'ns', '-g', 'SEATA_GROUP', '-u', 'client', '-w', 'pass&+word', *args],
            cwd=self.root, env=dict(os.environ, NO_PROXY='127.0.0.1', no_proxy='127.0.0.1'),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=10)
        self.assertEqual(success, result.returncode == 0, result.stdout)
        self.assertNotIn(b'pass&+word', result.stdout)
        self.assertNotIn(b'test-secret', result.stdout)
        return self.server.requests.copy()

    def test_single_data_id(self):
        content = '# settings\nname=广州 test & 50%+a=b\nempty=\npassword=test-secret\n'
        self.config.write_text(content, encoding='utf-8')
        requests = self.upload('-d', 'seataServer.properties')
        self.assertEqual(requests, [('/nacos/v1/cs/configs', {
            'dataId': ['seataServer.properties'], 'content': [content], 'type': ['properties'],
            'tenant': ['ns'], 'group': ['SEATA_GROUP'], 'username': ['client'], 'password': ['pass&+word']
        })])

    def test_default_uses_one_request_per_key(self):
        self.config.write_text('# comment\n\nname=foo bar\nrate = 999999\nurl=a=b&c+d', encoding='utf-8')
        requests = self.upload()
        self.assertEqual([(p['dataId'], p['content']) for _, p in requests],
                         [(['name'], ['foo bar']), (['rate'], ['999999']), (['url'], ['a=b&c+d'])])

    def test_rejected_publish_fails(self):
        self.config.write_text('store.mode=db', encoding='utf-8')
        for self.server.status, self.server.reply in ((200, b'false'), (302, b'true'), (500, b'true')):
            requests = self.upload('-d', 'seataServer.properties', success=False)
            self.assertEqual(len(requests), 1)

    def test_per_key_failure_is_reported_after_remaining_keys(self):
        self.config.write_text('store.mode=db\ntransport.protocol=seata', encoding='utf-8')
        self.server.reply = b'false'
        requests = self.upload(success=False)
        self.assertEqual(len(requests), 2)

    def test_empty_data_id_or_missing_file_does_not_publish(self):
        requests = self.upload('-d', 'seataServer.properties', success=False)
        self.assertFalse(requests)
        self.config.write_text('store.mode=db', encoding='utf-8')
        requests = self.upload('-d', '', success=False)
        self.assertFalse(requests)

    def test_blank_file_cannot_overwrite_an_existing_config(self):
        self.config.write_text('  \r\n', encoding='utf-8')
        self.assertFalse(self.upload('-d', 'seataServer.properties', success=False))

    def test_rejects_unexpected_arguments_before_upload(self):
        self.config.write_text('mode=db', encoding='utf-8')
        self.assertFalse(self.upload('invalid', '-d', 'seataServer.properties', success=False))


class ShellNacosConfigTest(NacosConfigChecks, unittest.TestCase):
    command = ('sh', 'nacos-config.sh')

    def test_environment_defaults(self):
        self.config.write_text('mode=db', encoding='utf-8')
        env = dict(os.environ, host='127.0.0.1', port=str(self.server.server_port),
                   group='custom', tenant='example', username='', password='',
                   NO_PROXY='127.0.0.1', no_proxy='127.0.0.1')
        subprocess.run(['sh', str(self.nacos / 'nacos-config.sh')], env=env, cwd=self.root,
                       timeout=10, check=True, stdout=subprocess.PIPE)
        self.assertEqual(self.server.requests[0][1]['group'], ['custom'])
        self.assertEqual(self.server.requests[0][1]['tenant'], ['example'])


class PythonNacosConfigTest(NacosConfigChecks, unittest.TestCase):
    command = (sys.executable, 'nacos-config.py')
