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

import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  OnDestroy,
  linkedSignal,
  signal,
  ChangeDetectionStrategy,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatSnackBar } from '@angular/material/snack-bar';
import { Subscription, finalize } from 'rxjs';
import { MaterialModule } from 'src/app/material.module';
import {
  RegistrarService,
  StringListItem,
} from 'src/app/registrar/registrar.service';
import {
  GlobalLoader,
  GlobalLoaderService,
} from 'src/app/shared/services/globalLoader.service';
import {
  MAX_CERT_LIST_ENTRIES,
  SecurityService,
  apiToUiConverter,
} from './security.service';

type SecurityListField =
  | 'ipAddressAllowList'
  | 'allowedEppClientCertificateHostnames'
  | 'revokedClientCertificateHashes';

@Component({
  selector: 'app-security-edit',
  imports: [FormsModule, MaterialModule],
  templateUrl: './securityEdit.component.html',
  styleUrls: ['./securityEdit.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SecurityEditComponent implements GlobalLoader, OnDestroy {
  readonly maxCertListEntries = MAX_CERT_LIST_ENTRIES;
  dataSource = linkedSignal(() =>
    apiToUiConverter(this.registrarService.registrar())
  );
  isUpdating = signal(false);
  private saveSubscription?: Subscription;

  constructor(
    public securityService: SecurityService,
    private _snackBar: MatSnackBar,
    public registrarService: RegistrarService,
    protected globalLoader: GlobalLoaderService
  ) {}

  loadingTimeout() {
    this._snackBar.open('Timeout updating security settings');
  }

  ngOnDestroy() {
    this.saveSubscription?.unsubscribe();
    this.globalLoader.stopGlobalLoader(this);
  }

  addEntry(field: SecurityListField) {
    this.dataSource.update((ds) => {
      const current = ds[field] || [];
      if (
        field !== 'ipAddressAllowList' &&
        current.length >= this.maxCertListEntries
      ) {
        return ds;
      }
      return {
        ...ds,
        [field]: [...current, { value: '' }],
      };
    });
  }

  removeEntry(field: SecurityListField, entry: StringListItem) {
    this.dataSource.update((ds) => ({
      ...ds,
      [field]: (ds[field] || []).filter((item) => item !== entry),
    }));
  }

  save() {
    if (!this.registrarService.registrar() || this.isUpdating()) {
      return;
    }
    this.saveSubscription?.unsubscribe();
    this.isUpdating.set(true);
    this.globalLoader.startGlobalLoader(this);
    this.saveSubscription = this.securityService
      .saveChanges(this.dataSource())
      .pipe(
        finalize(() => {
          this.isUpdating.set(false);
          this.globalLoader.stopGlobalLoader(this);
        })
      )
      .subscribe({
        complete: () => {
          this.goBack();
        },
        error: (err: HttpErrorResponse) => {
          const message =
            typeof err.error === 'string' && err.error
              ? err.error
              : err.message;
          this._snackBar.open(message);
        },
      });
  }

  goBack() {
    this.securityService.isEditingSecurity.set(false);
  }
}
