// Copyright 2024 The Nomulus Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

import { Injectable, computed, signal } from '@angular/core';
import { switchMap } from 'rxjs';
import {
  RegistrarService,
  SecuritySettings,
  SecuritySettingsBackendModel,
  StringListItem,
} from 'src/app/registrar/registrar.service';
import { BackendService } from 'src/app/shared/services/backend.service';
import { UserDataService } from 'src/app/shared/services/userData.service';

export const MAX_CERT_LIST_ENTRIES = 20;

export interface EppPasswordBackendModel {
  registrarId: string;
  oldPassword: string;
  newPassword: string;
  newPasswordRepeat: string;
}

function toItems(values?: Array<string>): Array<StringListItem> {
  return (values || []).map((value) => ({ value }));
}

function fromItems(items: Array<StringListItem>): Array<string> {
  return items
    .map((item) => item.value.trim())
    .filter((value) => value.length > 0);
}

function listsEqual(a: Array<string>, b: Array<string>): boolean {
  return a.length === b.length && a.every((val, index) => val === b[index]);
}

export function apiToUiConverter(
  securitySettings: SecuritySettingsBackendModel = {}
): SecuritySettings {
  return {
    ...securitySettings,
    ipAddressAllowList: toItems(securitySettings.ipAddressAllowList),
    allowedEppClientCertificateHostnames: toItems(
      securitySettings.allowedEppClientCertificateHostnames
    ),
    revokedClientCertificateHashes: toItems(
      securitySettings.revokedClientCertificateHashes
    ),
  };
}

export function uiToApiConverter(
  securitySettings: SecuritySettings
): SecuritySettingsBackendModel {
  const {
    ipAddressAllowList,
    allowedEppClientCertificateHostnames,
    revokedClientCertificateHashes,
    ...rest
  } = securitySettings;
  const result: SecuritySettingsBackendModel = {
    ...rest,
    ipAddressAllowList: fromItems(ipAddressAllowList || []),
  };
  if (allowedEppClientCertificateHostnames !== undefined) {
    result.allowedEppClientCertificateHostnames = fromItems(
      allowedEppClientCertificateHostnames
    );
  }
  if (revokedClientCertificateHashes !== undefined) {
    result.revokedClientCertificateHashes = fromItems(
      revokedClientCertificateHashes
    );
  }
  return result;
}

@Injectable({
  providedIn: 'root',
})
export class SecurityService {
  securitySettings: SecuritySettings = {};
  isEditingSecurity = signal(false);
  isEditingPassword = signal(false);
  allowEppClientCertHostnameAuth = computed(() =>
    Boolean(this.userDataService.userData()?.allowEppClientCertHostnameAuth)
  );

  constructor(
    private backend: BackendService,
    private registrarService: RegistrarService,
    private userDataService: UserDataService
  ) {}

  saveChanges(newSecuritySettings: SecuritySettings) {
    const payload = uiToApiConverter(newSecuritySettings);
    if (!this.allowEppClientCertHostnameAuth()) {
      delete payload.allowedEppClientCertificateHostnames;
      delete payload.revokedClientCertificateHashes;
    } else {
      const currentRegistrar = this.registrarService.registrar?.();
      if (currentRegistrar) {
        if (
          payload.allowedEppClientCertificateHostnames !== undefined &&
          listsEqual(
            payload.allowedEppClientCertificateHostnames,
            (currentRegistrar.allowedEppClientCertificateHostnames || []).map(
              (value) => value.trim()
            )
          )
        ) {
          delete payload.allowedEppClientCertificateHostnames;
        }
        if (
          payload.revokedClientCertificateHashes !== undefined &&
          listsEqual(
            payload.revokedClientCertificateHashes,
            (currentRegistrar.revokedClientCertificateHashes || []).map(
              (value) => value.trim()
            )
          )
        ) {
          delete payload.revokedClientCertificateHashes;
        }
      }
    }
    return this.backend
      .postSecuritySettings(this.registrarService.registrarId(), payload)
      .pipe(
        switchMap(() => {
          return this.registrarService.loadRegistrars();
        })
      );
  }

  saveEppPassword(data: EppPasswordBackendModel) {
    return this.backend.postEppPasswordUpdate(data).pipe(
      switchMap(() => {
        return this.registrarService.loadRegistrars();
      })
    );
  }
}
