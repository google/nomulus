-- Copyright 2026 The Nomulus Authors. All Rights Reserved.
--
-- Licensed under the Apache License, Version 2.0 (the "License");
-- you may not use this file except in compliance with the License.
-- You may obtain a copy of the License at
--
--     http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.

CREATE TABLE "DomainAdminServerStatus" (
    domain_repo_id text NOT NULL,
    status text NOT NULL,
    applied_by text,
    applied_time timestamptz NOT NULL,
    reason text,
    PRIMARY KEY (domain_repo_id, status),
    CONSTRAINT chk_domain_admin_server_status_status
        CHECK (status IN (
            'SERVER_DELETE_PROHIBITED',
            'SERVER_HOLD',
            'SERVER_RENEW_PROHIBITED',
            'SERVER_TRANSFER_PROHIBITED',
            'SERVER_UPDATE_PROHIBITED'
        )),
    CONSTRAINT fk_domain_admin_server_status_domain_repo_id
        FOREIGN KEY (domain_repo_id)
        REFERENCES "Domain"(repo_id)
        ON DELETE CASCADE
        DEFERRABLE INITIALLY DEFERRED
);
