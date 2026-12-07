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

import { TestBed } from '@angular/core/testing';

import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { signal, WritableSignal } from '@angular/core';
import { MatSnackBar } from '@angular/material/snack-bar';
import { of } from 'rxjs';
import {
  Registrar,
  RegistrarService,
  SecuritySettings,
  SecuritySettingsBackendModel,
} from 'src/app/registrar/registrar.service';
import { BackendService } from 'src/app/shared/services/backend.service';
import {
  UserData,
  UserDataService,
} from 'src/app/shared/services/userData.service';
import {
  EppPasswordBackendModel,
  SecurityService,
  apiToUiConverter,
  uiToApiConverter,
} from './security.service';

const BASE_USER_DATA: UserData = {
  allowEppClientCertHostnameAuth: false,
  globalRole: 'FTE',
  isAdmin: true,
  productName: 'Nomulus',
  supportEmail: 'support@example.com',
  supportPhoneNumber: '+1',
  technicalDocsUrl: 'test',
};

describe('SecurityService', () => {
  const uiMockData: SecuritySettings = {
    clientCertificate: 'clientCertificateTest',
    failoverClientCertificate: 'failoverClientCertificateTest',
    ipAddressAllowList: [{ value: '123.123.123.123' }],
    allowedEppClientCertificateHostnames: [{ value: 'epp.registrar.example' }],
    revokedClientCertificateHashes: [{ value: 'abc123revokedhash' }],
  };
  const apiMockData: SecuritySettingsBackendModel = {
    clientCertificate: 'clientCertificateTest',
    failoverClientCertificate: 'failoverClientCertificateTest',
    ipAddressAllowList: ['123.123.123.123'],
    allowedEppClientCertificateHostnames: ['epp.registrar.example'],
    revokedClientCertificateHashes: ['abc123revokedhash'],
  };

  let service: SecurityService;
  let backendService: BackendService;
  let loadRegistrarsSpy: ReturnType<typeof vi.fn>;
  let registrarSignal: WritableSignal<Registrar | undefined>;
  let userDataSignal: WritableSignal<UserData | undefined>;

  beforeEach(() => {
    loadRegistrarsSpy = vi.fn().mockReturnValue(of([]));
    registrarSignal = signal<Registrar | undefined>(undefined);
    userDataSignal = signal<UserData | undefined>(undefined);
    TestBed.configureTestingModule({
      providers: [
        MatSnackBar,
        SecurityService,
        BackendService,
        {
          provide: RegistrarService,
          useValue: {
            registrarId: signal('reg-1'),
            registrar: registrarSignal,
            loadRegistrars: loadRegistrarsSpy,
          },
        },
        {
          provide: UserDataService,
          useValue: { userData: userDataSignal },
        },
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    backendService = TestBed.inject(BackendService);
    service = TestBed.inject(SecurityService);
  });

  it('should convert from api to ui including empty defaults', () => {
    expect(apiToUiConverter(apiMockData)).toEqual(uiMockData);
    expect(apiToUiConverter()).toEqual({
      ipAddressAllowList: [],
      allowedEppClientCertificateHostnames: [],
      revokedClientCertificateHashes: [],
    });
  });

  it('should convert from ui to api and trim/filter out empty entries', () => {
    expect(
      uiToApiConverter({
        ...uiMockData,
        ipAddressAllowList: [
          { value: ' 123.123.123.123 ' },
          { value: '  ' },
          { value: '' },
        ],
        allowedEppClientCertificateHostnames: [
          { value: ' epp.registrar.example ' },
          { value: '   ' },
          { value: '' },
        ],
        revokedClientCertificateHashes: [
          { value: ' abc123revokedhash ' },
          { value: '  ' },
        ],
      })
    ).toEqual(apiMockData);
  });

  it('should omit hostname and revoked hash fields from api payload when undefined', () => {
    const converted = uiToApiConverter({
      clientCertificate: 'clientCertificateTest',
      ipAddressAllowList: [{ value: '123.123.123.123' }],
    });
    expect(converted).toEqual({
      clientCertificate: 'clientCertificateTest',
      ipAddressAllowList: ['123.123.123.123'],
    });
    expect('allowedEppClientCertificateHostnames' in converted).toBe(false);
    expect('revokedClientCertificateHashes' in converted).toBe(false);
  });

  it('should preserve explicit empty arrays and default missing ipAddressAllowList', () => {
    const emptyDefault = uiToApiConverter({});
    expect(emptyDefault).toEqual({ ipAddressAllowList: [] });
    expect('allowedEppClientCertificateHostnames' in emptyDefault).toBe(false);
    expect('revokedClientCertificateHashes' in emptyDefault).toBe(false);

    const cleared = uiToApiConverter({
      allowedEppClientCertificateHostnames: [],
      revokedClientCertificateHashes: [{ value: '   ' }],
    });
    expect(cleared).toEqual({
      ipAddressAllowList: [],
      allowedEppClientCertificateHostnames: [],
      revokedClientCertificateHashes: [],
    });
    expect('allowedEppClientCertificateHostnames' in cleared).toBe(true);
    expect('revokedClientCertificateHashes' in cleared).toBe(true);
  });

  it('should reflect allowEppClientCertHostnameAuth from UserDataService', () => {
    expect(service.allowEppClientCertHostnameAuth()).toBe(false);
    userDataSignal.set({ ...BASE_USER_DATA });
    expect(service.allowEppClientCertHostnameAuth()).toBe(false);
    userDataSignal.update((u) => ({
      ...u!,
      allowEppClientCertHostnameAuth: true,
    }));
    expect(service.allowEppClientCertHostnameAuth()).toBe(true);
  });

  it.each([
    ['userData is undefined', undefined],
    [
      'flag is false',
      { ...BASE_USER_DATA, allowEppClientCertHostnameAuth: false },
    ],
  ])(
    'should omit hostname and revoked hash fields in saveChanges when %s',
    (_, userData) => {
      userDataSignal.set(userData);
      const postSpy = vi
        .spyOn(backendService, 'postSecuritySettings')
        .mockReturnValue(of(apiMockData));

      service.saveChanges(uiMockData).subscribe();

      const expectedPayload: SecuritySettingsBackendModel = {
        clientCertificate: 'clientCertificateTest',
        failoverClientCertificate: 'failoverClientCertificateTest',
        ipAddressAllowList: ['123.123.123.123'],
      };
      expect(postSpy).toHaveBeenCalledWith('reg-1', expectedPayload);
      const actualPayload = postSpy.mock.calls[0][1];
      expect('allowedEppClientCertificateHostnames' in actualPayload).toBe(
        false
      );
      expect('revokedClientCertificateHashes' in actualPayload).toBe(false);
      expect(loadRegistrarsSpy).toHaveBeenCalled();
    }
  );

  it('should include changed hostname and revoked hash fields in saveChanges when flag is active', () => {
    userDataSignal.set({
      ...BASE_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ipAddressAllowList: ['123.123.123.123'],
    } as Registrar);
    const postSpy = vi
      .spyOn(backendService, 'postSecuritySettings')
      .mockReturnValue(of(apiMockData));

    service.saveChanges(uiMockData).subscribe();

    expect(postSpy).toHaveBeenCalledWith('reg-1', apiMockData);
    expect(loadRegistrarsSpy).toHaveBeenCalled();
  });

  it('should omit unchanged hostname and revoked hash fields in saveChanges to prevent stale overwrites', () => {
    userDataSignal.set({
      ...BASE_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      clientCertificate: 'clientCertificateTest',
      failoverClientCertificate: 'failoverClientCertificateTest',
      ipAddressAllowList: ['123.123.123.123'],
      allowedEppClientCertificateHostnames: ['epp.registrar.example'],
      revokedClientCertificateHashes: ['abc123revokedhash'],
    } as Registrar);
    const postSpy = vi
      .spyOn(backendService, 'postSecuritySettings')
      .mockReturnValue(of(apiMockData));

    service
      .saveChanges({
        ...uiMockData,
        ipAddressAllowList: [
          { value: '123.123.123.123' },
          { value: '10.0.0.1/32' },
        ],
      })
      .subscribe();

    const actualPayload = postSpy.mock.calls[0][1];
    expect(actualPayload).toEqual({
      clientCertificate: 'clientCertificateTest',
      failoverClientCertificate: 'failoverClientCertificateTest',
      ipAddressAllowList: ['123.123.123.123', '10.0.0.1/32'],
    });
    expect('allowedEppClientCertificateHostnames' in actualPayload).toBe(false);
    expect('revokedClientCertificateHashes' in actualPayload).toBe(false);
  });

  it('should include empty revoked hashes array when clearing previously stored hashes', () => {
    userDataSignal.set({
      ...BASE_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ipAddressAllowList: ['123.123.123.123'],
      allowedEppClientCertificateHostnames: ['epp.registrar.example'],
      revokedClientCertificateHashes: ['hashToClear'],
    } as Registrar);
    const postSpy = vi
      .spyOn(backendService, 'postSecuritySettings')
      .mockReturnValue(of(apiMockData));

    service
      .saveChanges({
        ipAddressAllowList: [{ value: '123.123.123.123' }],
        allowedEppClientCertificateHostnames: [
          { value: 'epp.registrar.example' },
        ],
        revokedClientCertificateHashes: [],
      })
      .subscribe();

    const actualPayload = postSpy.mock.calls[0][1];
    expect(actualPayload).toEqual({
      ipAddressAllowList: ['123.123.123.123'],
      revokedClientCertificateHashes: [],
    });
    expect('allowedEppClientCertificateHostnames' in actualPayload).toBe(false);
    expect('revokedClientCertificateHashes' in actualPayload).toBe(true);
  });

  it('should save EPP password update via backend and reload registrars', () => {
    const payload: EppPasswordBackendModel = {
      registrarId: 'reg-1',
      oldPassword: 'oldPassword1',
      newPassword: 'newPassword1',
      newPasswordRepeat: 'newPassword1',
    };
    const postSpy = vi
      .spyOn(backendService, 'postEppPasswordUpdate')
      .mockReturnValue(of(payload));

    service.saveEppPassword(payload).subscribe();

    expect(postSpy).toHaveBeenCalledWith(payload);
    expect(loadRegistrarsSpy).toHaveBeenCalled();
  });
});
