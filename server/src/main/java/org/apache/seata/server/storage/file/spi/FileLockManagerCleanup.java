/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.seata.server.storage.file.spi;

import org.apache.seata.server.session.GlobalSession;

import java.util.Collection;

/**
 * Optional cleanup owned by a legacy FILE lock provider.
 *
 * <p>The default runtime calls this before destroying its session manager, including after partial
 * recovery. Implementations must release only their runtime-owned transient resources for the supplied
 * sessions. Durable locks needed for restart must be preserved. Existing providers not implementing
 * this interface retain their own resource lifecycle; no unlock or global clear is imposed on them.
 */
public interface FileLockManagerCleanup {
    void closeFileLocks(Collection<GlobalSession> sessions);
}
