// Copyright 2026 The Nomulus Authors. All Rights Reserved.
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

import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  provideHttpClientTesting,
} from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { Observable } from 'rxjs';
import { SecuritySettingsBackendModel } from '../../registrar/registrar.service';
import { Contact } from '../../settings/contact/contact.service';
import { User } from '../../users/users.service';
import { BackendService } from './backend.service';

describe('BackendService query parameter encoding', () => {
  const SPECIAL = 'val&injected=1#frag+plus%20 space@host';
  const ENCODED = 'val%26injected=1%23frag%2Bplus%2520%20space@host';

  const poc: Contact = {
    name: 'Test',
    emailAddress: 'c@example.com',
    types: ['TECH'],
  };
  const sec: SecuritySettingsBackendModel = {
    ipAddressAllowList: ['192.0.2.1/32'],
  };
  const usr: User = { emailAddress: 'u@example.com', role: 'ACCOUNT_MANAGER' };
  const ote = { registrarId: 'ote', registrarEmail: 'a@example.com' };
  const lockBody = {
    domainName: 'example.tld',
    password: 'pw',
    isLock: true,
    relockDurationMillis: 3600000,
  };

  let httpMock: HttpTestingController;
  let service: BackendService;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        BackendService,
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    httpMock = TestBed.inject(HttpTestingController);
    service = TestBed.inject(BackendService);
  });

  afterEach(() => {
    httpMock.verify();
  });

  const expectRequest = (
    path: string,
    method: string,
    params: Record<string, string>,
    query: string,
    body?: unknown
  ) => {
    const url = `/console-api/${path}`;
    const req = httpMock.expectOne((r) => r.url === url);
    expect(req.request.method).toBe(method);
    expect(req.request.params.keys()).toEqual(Object.keys(params));
    for (const [key, value] of Object.entries(params)) {
      expect(req.request.params.get(key)).toBe(value);
    }
    expect(req.request.urlWithParams).toBe(`${url}?${query}`);
    if (body !== undefined) {
      expect(req.request.body).toEqual(body);
    }
    req.flush({});
  };

  const singleParamCases: Array<
    [
      string,
      string,
      (s: BackendService, val: string) => Observable<unknown>,
      unknown?,
      string?
    ]
  > = [
    ['GET', 'settings/contacts', (s, v) => s.getContacts(v)],
    ['PUT', 'settings/contacts', (s, v) => s.updateContact(v, poc), poc],
    ['POST', 'settings/contacts', (s, v) => s.createContact(v, poc), poc],
    [
      'DELETE',
      'settings/contacts',
      (s, v) => s.deleteContact(v, poc),
      JSON.stringify(poc),
    ],
    ['GET', 'settings/security', (s, v) => s.getSecuritySettings(v)],
    [
      'POST',
      'settings/security',
      (s, v) => s.postSecuritySettings(v, sec),
      sec,
    ],
    ['GET', 'users', (s, v) => s.getUsers(v)],
    ['POST', 'users', (s, v) => s.createUser(v, usr), usr],
    ['DELETE', 'users', (s, v) => s.deleteUser(v, usr), JSON.stringify(usr)],
    ['PUT', 'users', (s, v) => s.updateUser(v, usr), usr],
    [
      'POST',
      'registry-lock',
      (s, v) => s.registryLockDomain('example.tld', 'pw', 3600000, v, true),
      lockBody,
    ],
    ['GET', 'registry-lock', (s, v) => s.getLocks(v)],
    ['POST', 'ote', (s, v) => s.generateOte(ote, v), ote],
    ['GET', 'ote', (s, v) => s.getOteStatus(v)],
    [
      'POST',
      'registry-lock-verify',
      (s, c) => s.verifyRegistryLockRequest(c),
      {},
      'lockVerificationCode',
    ],
    [
      'GET',
      'password-reset-verify',
      (s, c) => s.getPasswordResetInformation(c),
      undefined,
      'resetRequestVerificationCode',
    ],
    [
      'POST',
      'password-reset-verify',
      (s, c) => s.finalizePasswordReset(c, 'newPassword123'),
      'newPassword123',
      'resetRequestVerificationCode',
    ],
  ];

  it.each(singleParamCases)(
    'encodes special characters for %s /console-api/%s',
    (method, path, invoke, body, param = 'registrarId') => {
      invoke(service, SPECIAL).subscribe();
      expectRequest(
        path,
        method,
        { [param]: SPECIAL },
        `${param}=${ENCODED}`,
        body
      );
    }
  );

  it('encodes all query parameters in getDomains without injection', () => {
    const checkpointTime = '2026-01-01T00:00:00+00:00';
    const searchTerm = 'ex&registrarId=evil#frag+1%20 a@b.tld';
    service
      .getDomains(SPECIAL, checkpointTime, 2, 25, 100, searchTerm)
      .subscribe();

    expectRequest(
      'domain-list',
      'GET',
      {
        registrarId: SPECIAL,
        checkpointTime,
        pageNumber: '2',
        resultsPerPage: '25',
        totalResults: '100',
        searchTerm,
      },
      `registrarId=${ENCODED}` +
        '&checkpointTime=2026-01-01T00:00:00%2B00:00' +
        '&pageNumber=2&resultsPerPage=25&totalResults=100' +
        '&searchTerm=ex%26registrarId=evil%23frag%2B1%2520%20a@b.tld'
    );
  });

  it.each([
    ['undefined', (s: BackendService) => s.getDomains('reg-1')],
    [
      'empty/zero',
      (s: BackendService) => s.getDomains('reg-1', '', 0, 0, 0, ''),
    ],
  ])('omits optional falsy parameters in getDomains (%s)', (_label, invoke) => {
    invoke(service).subscribe();
    expectRequest(
      'domain-list',
      'GET',
      { registrarId: 'reg-1' },
      'registrarId=reg-1'
    );
  });

  it('encodes getHistoryLog query params and omits empty userEmail', () => {
    const email = 'user+alias&x=1#frag%20 @example.com';
    service.getHistoryLog(SPECIAL, email).subscribe();
    expectRequest(
      'history',
      'GET',
      { registrarId: SPECIAL, consoleUserEmail: email },
      `registrarId=${ENCODED}&consoleUserEmail=user%2Balias%26x=1%23frag%2520%20@example.com`
    );

    for (const emptyEmail of [undefined, '']) {
      service.getHistoryLog('reg-1', emptyEmail).subscribe();
      expectRequest(
        'history',
        'GET',
        { registrarId: 'reg-1' },
        'registrarId=reg-1'
      );
    }
  });

  it('encodes bulkDomainAction query parameters', () => {
    const action = 'SUSPEND&extra=1#f+2%20 @x';
    service
      .bulkDomainAction(['example.tld'], 'policy', action, SPECIAL)
      .subscribe();
    expectRequest(
      'bulk-domain',
      'POST',
      { registrarId: SPECIAL, bulkDomainAction: action },
      `registrarId=${ENCODED}&bulkDomainAction=SUSPEND%26extra=1%23f%2B2%2520%20@x`,
      { domainList: ['example.tld'], reason: 'policy' }
    );
  });
});
