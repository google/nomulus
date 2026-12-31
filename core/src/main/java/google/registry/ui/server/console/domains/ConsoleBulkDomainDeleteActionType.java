// Copyright 2025 The Nomulus Authors. All Rights Reserved.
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

package google.registry.ui.server.console.domains;

import com.google.gson.JsonElement;
import google.registry.model.console.ConsolePermission;
import google.registry.model.console.ConsoleUpdateHistory;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainCommand;
import google.registry.model.eppinput.EppExtensions;
import google.registry.model.eppinput.EppInput;

/** An action that will run a delete EPP command on the given domain. */
public class ConsoleBulkDomainDeleteActionType extends ConsoleDomainActionType {

  public ConsoleBulkDomainDeleteActionType(JsonElement jsonElement) {
    super(jsonElement);
  }

  @Override
  ActionPlan planForDomain(Domain domain, String registryAdminClientId) {
    DomainCommand.Delete deleteCommand = new DomainCommand.Delete();
    deleteCommand.setTargetId(domain.getDomainName());
    return new ActionPlan.ExecuteEpp(
        marshalEppInput(
            EppInput.create(
                    EppInput.Delete.create(deleteCommand),
                    EppExtensions.toolMetadata(getReason(), true))
                .withClTrid("RegistryConsole")));
  }

  @Override
  public ConsolePermission getNecessaryPermission() {
    return ConsolePermission.EXECUTE_EPP_COMMANDS;
  }

  @Override
  public boolean runAsSuperuser() {
    return false;
  }

  @Override
  public ConsoleUpdateHistory.Type getConsoleUpdateHistoryType() {
    return ConsoleUpdateHistory.Type.DOMAIN_DELETE;
  }
}
