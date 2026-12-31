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

package google.registry.model.domain;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Strings.isNullOrEmpty;
import static google.registry.util.PreconditionsUtils.checkArgumentNotNull;

import google.registry.model.Buildable;
import google.registry.model.ImmutableObject;
import google.registry.model.domain.DomainAdminServerStatus.DomainAdminServerStatusId;
import google.registry.model.eppcommon.StatusValue;
import google.registry.persistence.VKey;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import java.io.Serializable;
import java.time.Instant;
import java.util.Optional;
import javax.annotation.Nullable;

/**
 * Tracks an individual registry-administrator-applied {@code SERVER_*} EPP status on a {@link
 * Domain} along with operator attribution and reason metadata.
 *
 * <p>Rows are keyed by {@code (domain_repo_id, status)} and deleted when the corresponding
 * administrator-applied status is removed.
 */
@Entity
@IdClass(DomainAdminServerStatusId.class)
public final class DomainAdminServerStatus extends ImmutableObject implements Buildable {

  @Id
  @Column(nullable = false)
  String domainRepoId;

  @Id
  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  StatusValue status;

  @Nullable String appliedBy;

  @Column(nullable = false)
  Instant appliedTime;

  @Nullable String reason;

  /** Creates a new {@link DomainAdminServerStatus} instance. */
  public static DomainAdminServerStatus create(
      String domainRepoId,
      StatusValue status,
      @Nullable String appliedBy,
      Instant appliedTime,
      @Nullable String reason) {
    return new Builder()
        .setDomainRepoId(domainRepoId)
        .setStatus(status)
        .setAppliedBy(appliedBy)
        .setAppliedTime(appliedTime)
        .setReason(reason)
        .build();
  }

  public String getDomainRepoId() {
    return domainRepoId;
  }

  public StatusValue getStatus() {
    return status;
  }

  public Optional<String> getAppliedBy() {
    return Optional.ofNullable(appliedBy);
  }

  public Instant getAppliedTime() {
    return appliedTime;
  }

  public Optional<String> getReason() {
    return Optional.ofNullable(reason);
  }

  @Override
  public VKey<DomainAdminServerStatus> createVKey() {
    return createVKey(domainRepoId, status);
  }

  public static VKey<DomainAdminServerStatus> createVKey(String domainRepoId, StatusValue status) {
    checkArgument(!isNullOrEmpty(domainRepoId), "Domain repo ID cannot be null or empty");
    checkArgumentNotNull(status, "Status cannot be null");
    checkArgument(status.isServerSettable(), "Status %s is not a server-settable status", status);
    return VKey.create(
        DomainAdminServerStatus.class, new DomainAdminServerStatusId(domainRepoId, status));
  }

  @Override
  public DomainAdminServerStatus clone() {
    return (DomainAdminServerStatus) super.clone();
  }

  @Override
  public Builder asBuilder() {
    return new Builder(clone(this));
  }

  @Nullable
  private static String normalizeOptionalText(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }

  /** Builder for {@link DomainAdminServerStatus}. */
  public static final class Builder extends Buildable.Builder<DomainAdminServerStatus> {
    public Builder() {}

    private Builder(DomainAdminServerStatus instance) {
      super(instance);
    }

    @Override
    public DomainAdminServerStatus build() {
      DomainAdminServerStatus instance = getInstance();
      checkArgument(
          !isNullOrEmpty(instance.domainRepoId), "Domain repo ID cannot be null or empty");
      checkArgumentNotNull(instance.status, "Status cannot be null");
      checkArgument(
          instance.status.isServerSettable(),
          "Status %s is not a server-settable status",
          instance.status);
      checkArgumentNotNull(instance.appliedTime, "Applied time cannot be null");
      instance.appliedBy = normalizeOptionalText(instance.appliedBy);
      instance.reason = normalizeOptionalText(instance.reason);
      return super.build();
    }

    public Builder setDomainRepoId(String domainRepoId) {
      getInstance().domainRepoId = domainRepoId;
      return this;
    }

    public Builder setStatus(StatusValue status) {
      getInstance().status = status;
      return this;
    }

    public Builder setAppliedBy(@Nullable String appliedBy) {
      getInstance().appliedBy = appliedBy;
      return this;
    }

    public Builder setAppliedTime(Instant appliedTime) {
      getInstance().appliedTime = appliedTime;
      return this;
    }

    public Builder setReason(@Nullable String reason) {
      getInstance().reason = reason;
      return this;
    }
  }

  /** Composite primary key for {@link DomainAdminServerStatus}. */
  public static final class DomainAdminServerStatusId extends ImmutableObject
      implements Serializable {

    private static final long serialVersionUID = 1L;

    String domainRepoId;
    StatusValue status;

    // Hibernate requires a no-arg constructor.
    @SuppressWarnings("unused")
    private DomainAdminServerStatusId() {}

    public DomainAdminServerStatusId(String domainRepoId, StatusValue status) {
      checkArgument(!isNullOrEmpty(domainRepoId), "Domain repo ID cannot be null or empty");
      checkArgumentNotNull(status, "Status cannot be null");
      this.domainRepoId = domainRepoId;
      this.status = status;
    }

    public String getDomainRepoId() {
      return domainRepoId;
    }

    public StatusValue getStatus() {
      return status;
    }

    @Override
    public DomainAdminServerStatusId clone() {
      return (DomainAdminServerStatusId) super.clone();
    }
  }
}
