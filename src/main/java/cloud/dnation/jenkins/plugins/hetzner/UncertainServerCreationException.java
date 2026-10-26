/*
 *     Copyright 2021 https://dnation.cloud
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package cloud.dnation.jenkins.plugins.hetzner;

/**
 * A server creation that failed in a way that does not tell whether the server exists: the request may
 * have reached the API, but there is no usable answer, or the answers do not settle it. The error code is
 * {@code null} if the response was lost or the answer of a successful request is unreadable.
 */
class UncertainServerCreationException extends ServerCreationException {
    private static final long serialVersionUID = 1L;

    UncertainServerCreationException(String message) {
        super(null, message);
    }

    UncertainServerCreationException(String errorCode, String message) {
        super(errorCode, message);
    }

    UncertainServerCreationException(Throwable cause) {
        super(null, String.valueOf(cause), cause);
    }

    UncertainServerCreationException(String errorCode, String message, Throwable cause) {
        super(errorCode, message, cause);
    }
}
