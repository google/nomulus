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

import {
  HttpClient,
  HttpErrorResponse,
  HttpParams,
} from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable, catchError, of, throwError } from 'rxjs';

import { DomainListResult } from 'src/app/domains/domainList.service';
import { DomainLocksResult } from 'src/app/domains/registryLock.service';
import { RegistryLockVerificationResponse } from 'src/app/lock/registryLockVerify.service';
import { OteCreateResponse } from 'src/app/ote/newOte.component';
import { OteStatusResponse } from 'src/app/ote/oteStatus.component';
import { User } from 'src/app/users/users.service';
import {
  Registrar,
  SecuritySettingsBackendModel,
  RdapRegistrarFields,
} from '../../registrar/registrar.service';
import { Contact } from '../../settings/contact/contact.service';
import { EppPasswordBackendModel } from '../../settings/security/security.service';
import { UserData } from './userData.service';
import { PasswordResetVerifyResponse } from '../components/passwordReset/passwordResetVerify.component';
import { HistoryRecord } from '../../history/history.service';

@Injectable()
export class BackendService {
  constructor(private http: HttpClient) {}

  errorCatcher<Type>(
    error: HttpErrorResponse,
    mockData?: Type
  ): Observable<Type> {
    // This is a temporary redirect to the old console until the new console
    // is fully released and enabled
    if (error.url && new URL(error.url).pathname === '/registrar') {
      window.location.href = error.url;
    }
    if (error.error instanceof Error) {
      // A client-side or network error occurred. Handle it accordingly.
      console.error('An error occurred:', error.error.message);
    } else {
      // The backend returned an unsuccessful response code.
      // The response body may contain clues as to what went wrong,
      console.error(
        `Backend returned code ${error.status}, body was: ${error.error}`
      );
    }

    if (mockData) {
      return of(<Type>mockData);
    } else {
      return throwError(() => error);
    }
  }

  getContacts(registrarId: string): Observable<Contact[]> {
    return this.http
      .get<Contact[]>('/console-api/settings/contacts', {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<Contact[]>(err)));
  }

  updateContact(registrarId: string, contact: Contact): Observable<Contact> {
    return this.http.put<Contact>('/console-api/settings/contacts', contact, {
      params: new HttpParams().set('registrarId', registrarId),
    });
  }

  createContact(registrarId: string, contact: Contact): Observable<Contact> {
    return this.http.post<Contact>('/console-api/settings/contacts', contact, {
      params: new HttpParams().set('registrarId', registrarId),
    });
  }

  deleteContact(registrarId: string, contact: Contact): Observable<Contact> {
    return this.http.delete<Contact>('/console-api/settings/contacts', {
      body: JSON.stringify(contact),
      params: new HttpParams().set('registrarId', registrarId),
    });
  }

  getDomains(
    registrarId: string,
    checkpointTime?: string,
    pageNumber?: number,
    resultsPerPage?: number,
    totalResults?: number,
    searchTerm?: string
  ): Observable<DomainListResult> {
    let params = new HttpParams().set('registrarId', registrarId);
    if (checkpointTime) {
      params = params.set('checkpointTime', checkpointTime);
    }
    if (pageNumber) {
      params = params.set('pageNumber', pageNumber);
    }
    if (resultsPerPage) {
      params = params.set('resultsPerPage', resultsPerPage);
    }
    if (totalResults) {
      params = params.set('totalResults', totalResults);
    }
    if (searchTerm) {
      params = params.set('searchTerm', searchTerm);
    }
    return this.http
      .get<DomainListResult>('/console-api/domain-list', { params })
      .pipe(catchError((err) => this.errorCatcher<DomainListResult>(err)));
  }

  getHistoryLog(registrarId: string, userEmail?: string) {
    let params = new HttpParams().set('registrarId', registrarId);
    if (userEmail) {
      params = params.set('consoleUserEmail', userEmail);
    }
    return this.http
      .get<HistoryRecord[]>('/console-api/history', { params })
      .pipe(catchError((err) => this.errorCatcher<HistoryRecord[]>(err)));
  }

  getRegistrars(): Observable<Registrar[]> {
    return this.http
      .get<Registrar[]>('/console-api/registrars')
      .pipe(catchError((err) => this.errorCatcher<Registrar[]>(err)));
  }

  createRegistrar(registrar: Registrar): Observable<Registrar> {
    return this.http
      .post<Registrar>('/console-api/registrars', registrar)
      .pipe(catchError((err) => this.errorCatcher<Registrar>(err)));
  }

  updateRegistrar(registrar: Registrar): Observable<Registrar> {
    return this.http
      .post<Registrar>('/console-api/registrar', registrar)
      .pipe(catchError((err) => this.errorCatcher<Registrar>(err)));
  }

  getSecuritySettings(
    registrarId: string
  ): Observable<SecuritySettingsBackendModel> {
    return this.http
      .get<SecuritySettingsBackendModel>('/console-api/settings/security', {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(
        catchError((err) =>
          this.errorCatcher<SecuritySettingsBackendModel>(err)
        )
      );
  }

  postSecuritySettings(
    registrarId: string,
    securitySettings: SecuritySettingsBackendModel
  ): Observable<SecuritySettingsBackendModel> {
    return this.http.post<SecuritySettingsBackendModel>(
      '/console-api/settings/security',
      securitySettings,
      {
        params: new HttpParams().set('registrarId', registrarId),
      }
    );
  }

  postEppPasswordUpdate(
    data: EppPasswordBackendModel
  ): Observable<EppPasswordBackendModel> {
    return this.http.post<EppPasswordBackendModel>(
      `/console-api/eppPassword`,
      data
    );
  }

  getUsers(registrarId: string): Observable<User[]> {
    return this.http
      .get<User[]>('/console-api/users', {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<User[]>(err)));
  }

  createUser(registrarId: string, maybeUser: User | null): Observable<User> {
    return this.http
      .post<User>('/console-api/users', maybeUser, {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<User>(err)));
  }

  deleteUser(registrarId: string, user: User): Observable<any> {
    return this.http
      .delete<any>('/console-api/users', {
        body: JSON.stringify(user),
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<any>(err)));
  }

  bulkDomainAction(
    domainNames: string[],
    reason: string,
    bulkDomainAction: string,
    registrarId: string
  ) {
    return this.http
      .post<any>(
        '/console-api/bulk-domain',
        {
          domainList: domainNames,
          reason,
        },
        {
          params: new HttpParams()
            .set('registrarId', registrarId)
            .set('bulkDomainAction', bulkDomainAction),
        }
      )
      .pipe(catchError((err) => this.errorCatcher<any>(err)));
  }

  updateUser(registrarId: string, updatedUser: User): Observable<any> {
    return this.http
      .put<User>('/console-api/users', updatedUser, {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<any>(err)));
  }

  getUserData(): Observable<UserData> {
    return this.http
      .get<UserData>('/console-api/userdata')
      .pipe(catchError((err) => this.errorCatcher<UserData>(err)));
  }

  postRdapRegistrarFields(
    rdapRegistrarFields: RdapRegistrarFields
  ): Observable<RdapRegistrarFields> {
    return this.http.post<RdapRegistrarFields>(
      '/console-api/settings/rdap-fields',
      rdapRegistrarFields
    );
  }

  registryLockDomain(
    domainName: string,
    password: string | undefined,
    relockDurationMillis: number | undefined,
    registrarId: string,
    isLock: boolean
  ) {
    return this.http.post(
      '/console-api/registry-lock',
      {
        domainName,
        password,
        isLock,
        relockDurationMillis,
      },
      {
        params: new HttpParams().set('registrarId', registrarId),
      }
    );
  }

  getLocks(registrarId: string): Observable<DomainLocksResult[]> {
    return this.http
      .get<DomainLocksResult[]>('/console-api/registry-lock', {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<DomainLocksResult[]>(err)));
  }

  generateOte(
    oteForm: Object,
    registrarId: string
  ): Observable<OteCreateResponse> {
    return this.http.post<OteCreateResponse>('/console-api/ote', oteForm, {
      params: new HttpParams().set('registrarId', registrarId),
    });
  }

  getOteStatus(registrarId: string) {
    return this.http
      .get<OteStatusResponse[]>('/console-api/ote', {
        params: new HttpParams().set('registrarId', registrarId),
      })
      .pipe(catchError((err) => this.errorCatcher<OteStatusResponse[]>(err)));
  }

  verifyRegistryLockRequest(
    lockVerificationCode: string
  ): Observable<RegistryLockVerificationResponse> {
    return this.http.post<RegistryLockVerificationResponse>(
      '/console-api/registry-lock-verify',
      {},
      {
        params: new HttpParams().set(
          'lockVerificationCode',
          lockVerificationCode
        ),
      }
    );
  }

  requestRegistryLockPasswordReset(
    registrarId: string,
    registryLockEmail: string
  ) {
    return this.http.post('/console-api/password-reset-request', {
      type: 'REGISTRY_LOCK',
      registrarId,
      registryLockEmail,
    });
  }

  requestEppPasswordReset(registrarId: string) {
    return this.http.post('/console-api/password-reset-request', {
      type: 'EPP',
      registrarId,
    });
  }

  getPasswordResetInformation(
    verificationCode: string
  ): Observable<PasswordResetVerifyResponse> {
    return this.http.get<PasswordResetVerifyResponse>(
      '/console-api/password-reset-verify',
      {
        params: new HttpParams().set(
          'resetRequestVerificationCode',
          verificationCode
        ),
      }
    );
  }

  finalizePasswordReset(verificationCode: string, newPassword: string) {
    return this.http.post('/console-api/password-reset-verify', newPassword, {
      params: new HttpParams().set(
        'resetRequestVerificationCode',
        verificationCode
      ),
    });
  }
}
