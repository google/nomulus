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

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { By } from '@angular/platform-browser';

import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { signal, WritableSignal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatDialog } from '@angular/material/dialog';
import { MatSnackBar } from '@angular/material/snack-bar';
import { of, Subject, throwError } from 'rxjs';
import { MaterialModule } from 'src/app/material.module';
import {
  Registrar,
  RegistrarService,
} from 'src/app/registrar/registrar.service';
import { BackendService } from 'src/app/shared/services/backend.service';
import { GlobalLoaderService } from 'src/app/shared/services/globalLoader.service';
import {
  UserData,
  UserDataService,
} from 'src/app/shared/services/userData.service';
import { EppPasswordEditComponent } from './eppPasswordEdit.component';
import { SecurityComponent } from './security.component';
import { MAX_CERT_LIST_ENTRIES, SecurityService } from './security.service';
import { SecurityEditComponent } from './securityEdit.component';

const DEFAULT_USER_DATA: UserData = {
  allowEppClientCertHostnameAuth: false,
  globalRole: 'FTE',
  isAdmin: true,
  productName: 'Nomulus',
  supportEmail: 'support@example.com',
  supportPhoneNumber: '+1 (212) 867 5309',
  technicalDocsUrl: 'test',
};

const DEFAULT_REGISTRAR = {
  registrarId: 'reg-1',
  ipAddressAllowList: ['123.123.123.123'],
} as Registrar;

describe('SecurityComponent & EppPasswordEditComponent', () => {
  let component: SecurityComponent;
  let fixture: ComponentFixture<SecurityComponent>;
  let saveSpy: ReturnType<typeof vi.fn>;
  let saveEppPasswordSpy: ReturnType<typeof vi.fn>;
  let loadRegistrarsSpy: ReturnType<typeof vi.fn>;
  let securityServiceStub: SecurityService;
  let registrarSignal: WritableSignal<Registrar | undefined>;
  let registrarIdSignal: WritableSignal<string>;
  let userDataSignal: WritableSignal<UserData | undefined>;

  beforeEach(async () => {
    registrarSignal = signal<Registrar | undefined>({
      ...DEFAULT_REGISTRAR,
      ipAddressAllowList: [...DEFAULT_REGISTRAR.ipAddressAllowList!],
    });
    registrarIdSignal = signal('reg-1');
    loadRegistrarsSpy = vi.fn().mockReturnValue(of([]));
    userDataSignal = signal<UserData | undefined>({ ...DEFAULT_USER_DATA });
    await TestBed.configureTestingModule({
      imports: [
        SecurityEditComponent,
        EppPasswordEditComponent,
        SecurityComponent,
        MaterialModule,
        FormsModule,
      ],
      providers: [
        BackendService,
        SecurityService,
        {
          provide: RegistrarService,
          useValue: {
            registrar: registrarSignal,
            registrarId: registrarIdSignal,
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
    }).compileComponents();

    securityServiceStub = TestBed.inject(SecurityService);
    saveSpy = vi
      .spyOn(securityServiceStub, 'saveChanges')
      .mockReturnValue(of([]));
    saveEppPasswordSpy = vi
      .spyOn(securityServiceStub, 'saveEppPassword')
      .mockReturnValue(of([]));

    fixture = TestBed.createComponent(SecurityComponent);
    component = fixture.componentInstance;
  });

  it('should render security elements', async () => {
    fixture.detectChanges();
    await fixture.whenStable();
    const listElems: Array<HTMLElement> = Array.from(
      fixture.nativeElement.querySelectorAll('span.console-app__list-value')
    );
    expect(listElems).toHaveLength(8);
    expect(listElems.map((e) => e.textContent)).toEqual([
      'Change the password used for EPP logins',
      '••••••••••••••',
      'Restrict access to EPP production servers to the following IP/IPv6 addresses, or ranges like 1.1.1.0/24',
      '123.123.123.123',
      'X.509 PEM certificate for EPP production access',
      'No client certificate on file.',
      'X.509 PEM backup certificate for EPP production access',
      'No failover certificate on file.',
    ]);
  });

  it('should re-render IP allowlist when registrar signal updates asynchronously', async () => {
    registrarSignal.set(undefined);
    fixture.detectChanges();
    await fixture.whenStable();

    expect(fixture.nativeElement.textContent).toContain(
      'No IP addresses on file.'
    );

    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      ipAddressAllowList: ['1.1.1.0/24', '1.9.9.0/24'],
    });
    fixture.detectChanges();
    await fixture.whenStable();

    const listValues: Array<string | null> = Array.from(
      fixture.nativeElement.querySelectorAll('span.console-app__list-value'),
      (e: HTMLElement) => e.textContent
    );
    expect(listValues).toContain('1.1.1.0/24');
    expect(listValues).toContain('1.9.9.0/24');
  });

  it('should disable Edit/Save and ignore save() when registrar is undefined', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set(undefined);
    fixture.detectChanges();
    await fixture.whenStable();

    const editBtn: HTMLButtonElement = fixture.nativeElement.querySelector(
      'button[aria-label="Edit security settings"]'
    );
    expect(editBtn.disabled).toBe(true);
    component.editSecurity();
    expect(securityServiceStub.isEditingSecurity()).toBe(false);

    const editFixture = TestBed.createComponent(SecurityEditComponent);
    editFixture.detectChanges();
    await editFixture.whenStable();

    const saveBtn: HTMLButtonElement = editFixture.nativeElement.querySelector(
      '.settings-security__edit-save'
    );
    expect(saveBtn.disabled).toBe(true);
    editFixture.componentInstance.save();
    expect(saveSpy).not.toHaveBeenCalled();
    expect(editFixture.componentInstance.isUpdating()).toBe(false);
  });

  it('should remove ip', async () => {
    fixture.detectChanges();
    await fixture.whenStable();

    const editBtn = fixture.nativeElement.querySelector(
      'button[aria-label="Edit security settings"]'
    );
    editBtn.click();

    fixture.detectChanges();
    await fixture.whenStable();

    const removeIpBtn = fixture.nativeElement.querySelector(
      '.console-app__removeIp'
    );
    removeIpBtn.click();

    fixture.detectChanges();
    await fixture.whenStable();

    const saveBtn = fixture.nativeElement.querySelector(
      '.settings-security__edit-save'
    );
    saveBtn.click();

    fixture.detectChanges();
    await fixture.whenStable();

    expect(saveSpy).toHaveBeenCalledWith({
      registrarId: 'reg-1',
      ipAddressAllowList: [],
      allowedEppClientCertificateHostnames: [],
      revokedClientCertificateHashes: [],
    });
  });

  it('should toggle isEditingSecurity and isEditingPassword', () => {
    expect(component.securityService.isEditingSecurity()).toBe(false);
    component.editSecurity();
    expect(component.securityService.isEditingSecurity()).toBe(true);

    expect(component.securityService.isEditingPassword()).toBe(false);
    component.editEppPassword();
    expect(component.securityService.isEditingPassword()).toBe(true);
  });

  it('should call save with updated clientCertificate', async () => {
    fixture.detectChanges();
    await fixture.whenStable();

    const editBtn = fixture.nativeElement.querySelector(
      'button[aria-label="Edit security settings"]'
    );
    editBtn.click();

    fixture.detectChanges();
    await fixture.whenStable();

    const el = fixture.nativeElement.querySelector(
      '.console-app__clientCertificateValue'
    );
    el.value = 'test';
    el.dispatchEvent(new Event('input'));

    fixture.detectChanges();
    await fixture.whenStable();

    const saveBtn = fixture.nativeElement.querySelector(
      '.settings-security__edit-save'
    );
    saveBtn.click();

    await fixture.whenStable();
    expect(saveSpy).toHaveBeenCalledWith({
      registrarId: 'reg-1',
      ipAddressAllowList: [{ value: '123.123.123.123' }],
      allowedEppClientCertificateHostnames: [],
      revokedClientCertificateHashes: [],
      clientCertificate: 'test',
    });
  });

  it('should save EPP password and request EPP password reset in EppPasswordEditComponent', () => {
    const backendService = TestBed.inject(BackendService);
    const resetSpy = vi
      .spyOn(backendService, 'requestEppPasswordReset')
      .mockReturnValue(of({}));

    const eppFixture = TestBed.createComponent(EppPasswordEditComponent);
    const snackBarSpy = vi
      .spyOn(eppFixture.debugElement.injector.get(MatSnackBar), 'open')
      .mockReturnValue({} as any);
    const dialogSpy = vi
      .spyOn(eppFixture.debugElement.injector.get(MatDialog), 'open')
      .mockReturnValue({ afterClosed: () => of(true) } as any);
    const eppComponent = eppFixture.componentInstance;
    eppFixture.detectChanges();

    securityServiceStub.isEditingPassword.set(true);
    eppComponent.save({
      oldPassword: 'oldPass123',
      newPassword: 'newPass123',
      newPasswordRepeat: 'newPass123',
    });

    expect(saveEppPasswordSpy).toHaveBeenCalledWith({
      registrarId: 'reg-1',
      oldPassword: 'oldPass123',
      newPassword: 'newPass123',
      newPasswordRepeat: 'newPass123',
    });
    expect(securityServiceStub.isEditingPassword()).toBe(false);

    securityServiceStub.isEditingPassword.set(true);
    eppComponent.requestEppPasswordReset();
    expect(dialogSpy).toHaveBeenCalled();
    expect(resetSpy).toHaveBeenCalledWith('reg-1');
    expect(securityServiceStub.isEditingPassword()).toBe(false);

    saveEppPasswordSpy.mockReturnValueOnce(
      throwError(() => new HttpErrorResponse({ error: 'Wrong old password' }))
    );
    eppComponent.save({
      oldPassword: 'wrong',
      newPassword: 'newPass123',
      newPasswordRepeat: 'newPass123',
    });
    expect(snackBarSpy).toHaveBeenCalledWith('Wrong old password');
  });

  it.each([
    [
      'flag is inactive',
      { ...DEFAULT_USER_DATA, allowEppClientCertHostnameAuth: false },
    ],
    ['userData is undefined', undefined],
    [
      'allowEppClientCertHostnameAuth is omitted',
      {
        globalRole: 'FTE',
        isAdmin: true,
        productName: 'Nomulus',
        supportEmail: 'support@example.com',
        supportPhoneNumber: '+1 (212) 867 5309',
        technicalDocsUrl: 'test',
      } as UserData,
    ],
  ])(
    'should hide cert fields and omit them from backend POST when %s',
    async (_, userData) => {
      saveSpy.mockRestore();
      const postSpy = vi
        .spyOn(TestBed.inject(BackendService), 'postSecuritySettings')
        .mockReturnValue(of({}));

      userDataSignal.set(userData);
      registrarSignal.set({
        ...DEFAULT_REGISTRAR,
        allowedEppClientCertificateHostnames: ['epp.stored.example'],
        revokedClientCertificateHashes: ['storedHash123'],
      });
      fixture.detectChanges();
      await fixture.whenStable();

      expect(fixture.nativeElement.textContent).not.toContain(
        'Allowed EPP Client Certificate Hostnames'
      );
      expect(fixture.nativeElement.textContent).not.toContain(
        'Revoked Client Certificate Hashes'
      );

      fixture.nativeElement
        .querySelector('button[aria-label="Edit security settings"]')
        .click();
      fixture.detectChanges();
      await fixture.whenStable();

      expect(
        fixture.nativeElement.querySelector(
          '.console-app__allowedHostnameValue'
        )
      ).toBeNull();
      expect(
        fixture.nativeElement.querySelector('.console-app__revokedHashValue')
      ).toBeNull();

      fixture.nativeElement
        .querySelector('.settings-security__edit-save')
        .click();
      fixture.detectChanges();
      await fixture.whenStable();

      expect(postSpy).toHaveBeenCalledWith('reg-1', {
        registrarId: 'reg-1',
        ipAddressAllowList: ['123.123.123.123'],
      });
      const postedPayload = postSpy.mock.calls[0][1];
      expect('allowedEppClientCertificateHostnames' in postedPayload).toBe(
        false
      );
      expect('revokedClientCertificateHashes' in postedPayload).toBe(false);
    }
  );

  it('should render hostnames and revoked certificate hashes when flag is active', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    fixture.detectChanges();
    await fixture.whenStable();

    expect(fixture.nativeElement.textContent).toContain(
      'Allowed EPP Client Certificate Hostnames'
    );
    expect(fixture.nativeElement.textContent).toContain(
      'No allowed certificate hostnames on file.'
    );
    expect(fixture.nativeElement.textContent).toContain(
      'Revoked Client Certificate Hashes'
    );
    expect(fixture.nativeElement.textContent).toContain(
      'No revoked client certificate hashes on file.'
    );

    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: [
        'epp1.registrar.example',
        'epp2.registrar.example',
      ],
      revokedClientCertificateHashes: ['revokedHash1'],
    });
    fixture.detectChanges();
    await fixture.whenStable();

    const listValues: Array<string | null> = Array.from(
      fixture.nativeElement.querySelectorAll('span.console-app__list-value'),
      (e: HTMLElement) => e.textContent
    );
    expect(listValues).toContain('epp1.registrar.example');
    expect(listValues).toContain('epp2.registrar.example');
    expect(listValues).toContain('revokedHash1');
    expect(fixture.nativeElement.textContent).not.toContain(
      'No allowed certificate hostnames on file.'
    );
    expect(fixture.nativeElement.textContent).not.toContain(
      'No revoked client certificate hashes on file.'
    );
  });

  it('should add, remove, and save hostnames and revoked certificate hashes when flag is active', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: [
        'dup.registrar.example',
        'dup.registrar.example',
      ],
      revokedClientCertificateHashes: ['dupHash', 'dupHash'],
    });
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('button[aria-label="Edit security settings"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    // Remove only the first duplicate hostname row and add a new one.
    fixture.nativeElement.querySelector('.console-app__removeHostname').click();
    fixture.nativeElement
      .querySelector(
        'button[aria-label="Add new allowed certificate hostname"]'
      )
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    const hostnameRemoveBtns = fixture.nativeElement.querySelectorAll(
      '.console-app__removeHostname'
    );
    expect(hostnameRemoveBtns[1].getAttribute('aria-label')).toBe(
      'Remove empty hostname entry'
    );

    const hostnameInputs = fixture.nativeElement.querySelectorAll(
      '.console-app__allowedHostnameValue'
    );
    expect(hostnameInputs).toHaveLength(2);
    hostnameInputs[1].value = 'epp.new.example';
    hostnameInputs[1].dispatchEvent(new Event('input'));

    // Remove only the first duplicate revoked hash row and add a new one.
    fixture.nativeElement
      .querySelector('.console-app__removeRevokedHash')
      .click();
    fixture.nativeElement
      .querySelector('button[aria-label="Add new revoked certificate hash"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    const hashRemoveBtns = fixture.nativeElement.querySelectorAll(
      '.console-app__removeRevokedHash'
    );
    expect(hashRemoveBtns[1].getAttribute('aria-label')).toBe(
      'Remove empty revoked certificate hash'
    );

    const hashInputs = fixture.nativeElement.querySelectorAll(
      '.console-app__revokedHashValue'
    );
    expect(hashInputs).toHaveLength(2);
    hashInputs[1].value = 'newRevokedHash';
    hashInputs[1].dispatchEvent(new Event('input'));
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('.settings-security__edit-save')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    expect(saveSpy).toHaveBeenCalledWith({
      registrarId: 'reg-1',
      ipAddressAllowList: [{ value: '123.123.123.123' }],
      allowedEppClientCertificateHostnames: [
        { value: 'dup.registrar.example' },
        { value: 'epp.new.example' },
      ],
      revokedClientCertificateHashes: [
        { value: 'dupHash' },
        { value: 'newRevokedHash' },
      ],
    });
  });

  it('should enforce 20-entry limit on add buttons and prevent Enter key submit on cert inputs', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: Array.from(
        { length: MAX_CERT_LIST_ENTRIES },
        (_, i) => `epp${i}.registrar.example`
      ),
      revokedClientCertificateHashes: Array.from(
        { length: MAX_CERT_LIST_ENTRIES },
        (_, i) => `revokedHash${i}`
      ),
    });
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('button[aria-label="Edit security settings"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    const addHostnameBtn: HTMLButtonElement =
      fixture.nativeElement.querySelector(
        'button[aria-label="Add new allowed certificate hostname"]'
      );
    const addHashBtn: HTMLButtonElement = fixture.nativeElement.querySelector(
      'button[aria-label="Add new revoked certificate hash"]'
    );
    expect(addHostnameBtn.disabled).toBe(true);
    expect(addHashBtn.disabled).toBe(true);
    expect(fixture.nativeElement.textContent).toContain('20 / 20');

    const hostnameInput: HTMLInputElement = fixture.nativeElement.querySelector(
      '.console-app__allowedHostnameValue'
    );
    const enterEvent = new KeyboardEvent('keydown', {
      key: 'Enter',
      cancelable: true,
    });
    hostnameInput.dispatchEvent(enterEvent);
    expect(enterEvent.defaultPrevented).toBe(true);
    expect(saveSpy).not.toHaveBeenCalled();

    const backBtn: HTMLButtonElement = fixture.nativeElement.querySelector(
      'button[aria-label="Back to security settings"]'
    );
    backBtn.click();
    fixture.detectChanges();
    expect(securityServiceStub.isEditingSecurity()).toBe(false);
  });

  it('should add entries to initially empty lists and submit empty array when clearing revoked hashes', async () => {
    saveSpy.mockRestore();
    const postSpy = vi
      .spyOn(TestBed.inject(BackendService), 'postSecuritySettings')
      .mockReturnValue(of({}));

    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: undefined,
      revokedClientCertificateHashes: ['revokedHashToClear'],
    });
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('button[aria-label="Edit security settings"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    // Add first hostname to an initially empty list.
    fixture.nativeElement
      .querySelector(
        'button[aria-label="Add new allowed certificate hostname"]'
      )
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    const hostnameInput = fixture.nativeElement.querySelector(
      '.console-app__allowedHostnameValue'
    );
    hostnameInput.value = 'epp.first.example';
    hostnameInput.dispatchEvent(new Event('input'));

    // Remove the only revoked hash so [] is explicitly submitted to clear it.
    fixture.nativeElement
      .querySelector('.console-app__removeRevokedHash')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('.settings-security__edit-save')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    expect(postSpy).toHaveBeenCalledWith('reg-1', {
      registrarId: 'reg-1',
      ipAddressAllowList: ['123.123.123.123'],
      allowedEppClientCertificateHostnames: ['epp.first.example'],
      revokedClientCertificateHashes: [],
    });
  });

  it('should keep typed input values intact after HTTP 400 and handle non-string error payloads', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('button[aria-label="Edit security settings"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector(
        'button[aria-label="Add new allowed certificate hostname"]'
      )
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    const hostnameInput: HTMLInputElement = fixture.nativeElement.querySelector(
      '.console-app__allowedHostnameValue'
    );
    hostnameInput.value = 'epp.typed.example';
    hostnameInput.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    await fixture.whenStable();

    const editDebugEl = fixture.debugElement.query(
      By.directive(SecurityEditComponent)
    );
    const snackBarSpy = vi
      .spyOn(editDebugEl.injector.get(MatSnackBar), 'open')
      .mockReturnValue({} as any);
    saveSpy.mockReturnValueOnce(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 400,
            error:
              'Cannot clear allowed EPP client certificate hostnames once configured',
          })
      )
    );

    fixture.nativeElement
      .querySelector('.settings-security__edit-save')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    expect(snackBarSpy).toHaveBeenCalledWith(
      'Cannot clear allowed EPP client certificate hostnames once configured'
    );
    expect(securityServiceStub.isEditingSecurity()).toBe(true);
    expect(editDebugEl.componentInstance.isUpdating()).toBe(false);
    expect(TestBed.inject(GlobalLoaderService).isLoading()).toBe(false);
    expect(
      editDebugEl.componentInstance.dataSource()
        .allowedEppClientCertificateHostnames
    ).toEqual([{ value: 'epp.typed.example' }]);

    // Network ProgressEvent error should display err.message instead of [object ProgressEvent].
    saveSpy.mockReturnValueOnce(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 0,
            error: new ProgressEvent('error'),
            statusText: 'Unknown Error',
          })
      )
    );
    fixture.nativeElement
      .querySelector('.settings-security__edit-save')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    expect(snackBarSpy).toHaveBeenLastCalledWith(
      expect.stringContaining('Unknown Error')
    );
  });

  it('should not leak stale hostnames when switching registrars mid-edit and preserve edit mode on same-registrar refresh', async () => {
    userDataSignal.set({
      ...DEFAULT_USER_DATA,
      allowEppClientCertHostnameAuth: true,
    });
    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: ['epp.reg1.example'],
      revokedClientCertificateHashes: ['hashReg1'],
    });
    fixture.detectChanges();
    await fixture.whenStable();

    fixture.nativeElement
      .querySelector('button[aria-label="Edit security settings"]')
      .click();
    fixture.detectChanges();
    await fixture.whenStable();

    // Background refresh for the same registrarId should NOT kick the user out of edit mode.
    registrarSignal.set({
      ...DEFAULT_REGISTRAR,
      allowedEppClientCertificateHostnames: ['epp.reg1.example'],
      revokedClientCertificateHashes: ['hashReg1'],
    });
    fixture.detectChanges();
    await fixture.whenStable();
    expect(securityServiceStub.isEditingSecurity()).toBe(true);

    // Switching registrarId exits edit mode and clears stale values for the new registrar.
    registrarIdSignal.set('reg-2');
    registrarSignal.set({
      registrarId: 'reg-2',
      ipAddressAllowList: ['10.0.0.1'],
      allowedEppClientCertificateHostnames: ['epp.reg2.example'],
      revokedClientCertificateHashes: ['hashReg2'],
    } as Registrar);
    fixture.detectChanges();
    await fixture.whenStable();

    expect(securityServiceStub.isEditingSecurity()).toBe(false);
    expect(fixture.nativeElement.textContent).toContain('epp.reg2.example');
    expect(fixture.nativeElement.textContent).not.toContain('epp.reg1.example');
    expect(fixture.nativeElement.textContent).toContain('hashReg2');
    expect(fixture.nativeElement.textContent).not.toContain('hashReg1');
  });

  it('should stop global loader and unsubscribe in-flight save on SecurityEditComponent destroy', () => {
    vi.useFakeTimers();
    try {
      const editFixture = TestBed.createComponent(SecurityEditComponent);
      const snackBarSpy = vi
        .spyOn(editFixture.debugElement.injector.get(MatSnackBar), 'open')
        .mockReturnValue({} as any);
      const editComponent = editFixture.componentInstance;
      editFixture.detectChanges();

      const globalLoader = TestBed.inject(GlobalLoaderService);
      const pending$ = new Subject<Registrar[]>();
      saveSpy.mockReturnValue(pending$.asObservable());

      securityServiceStub.isEditingSecurity.set(true);
      editComponent.save();
      expect(globalLoader.isLoading()).toBe(true);

      editFixture.destroy();
      expect(globalLoader.isLoading()).toBe(false);

      // Late completion/error after destroy must not mutate editing state or open snackbar.
      pending$.complete();
      expect(securityServiceStub.isEditingSecurity()).toBe(true);

      vi.advanceTimersByTime(10000);
      expect(snackBarSpy).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it('should stop global loader on EppPasswordEditComponent destroy while save is pending', () => {
    vi.useFakeTimers();
    try {
      const eppFixture = TestBed.createComponent(EppPasswordEditComponent);
      const snackBarSpy = vi
        .spyOn(eppFixture.debugElement.injector.get(MatSnackBar), 'open')
        .mockReturnValue({} as any);
      const eppComponent = eppFixture.componentInstance;
      eppFixture.detectChanges();

      const globalLoader = TestBed.inject(GlobalLoaderService);
      const pending$ = new Subject<unknown>();
      saveEppPasswordSpy.mockReturnValue(pending$.asObservable());

      eppComponent.save({
        oldPassword: 'oldPass123',
        newPassword: 'newPass123',
        newPasswordRepeat: 'newPass123',
      });
      expect(globalLoader.isLoading()).toBe(true);

      eppFixture.destroy();
      expect(globalLoader.isLoading()).toBe(false);

      vi.advanceTimersByTime(10000);
      expect(snackBarSpy).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });
});
