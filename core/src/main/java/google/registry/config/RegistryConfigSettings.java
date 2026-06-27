// Copyright 2017 The Nomulus Authors. All Rights Reserved.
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

package google.registry.config;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The POJO that YAML config files are deserialized into. */
public class RegistryConfigSettings {

  public GcpProject gcpProject;
  public GSuite gSuite;
  public Auth auth;
  public CredentialOAuth credentialOAuth;
  public RegistryPolicy registryPolicy;
  public Hibernate hibernate;
  public CloudSql cloudSql;
  public CloudDns cloudDns;
  public Caching caching;
  public IcannReporting icannReporting;
  public Billing billing;
  public Rde rde;
  public RegistrarConsole registrarConsole;
  public Monitoring monitoring;
  public Misc misc;
  public Beam beam;
  public RegistryTool registryTool;
  public SslCertificateValidation sslCertificateValidation;
  public DnsUpdate dnsUpdate;
  public BulkPricingPackageMonitoring bulkPricingPackageMonitoring;
  public Bsa bsa;
  public MosApi mosapi;
  public Valkey valkey;
  public EppServer eppServer;

  /** Configuration options that apply to the entire GCP project. */
  public static class GcpProject {
    public String projectId;
    public long projectIdNumber;
    public String locationId;
    public boolean isLocal;
    public String baseDomain;
  }

  /** Configuration options for authenticating users. */
  public static class Auth {
    public List<String> allowedServiceAccountEmails;
    public String oauthClientId;
  }

  /** Configuration options for accessing Google APIs. */
  public static class CredentialOAuth {
    public List<String> defaultCredentialOauthScopes;
    public List<String> delegatedCredentialOauthScopes;
    public List<String> localCredentialOauthScopes;
    public int tokenRefreshDelaySeconds;
  }

  /** Configuration options for the G Suite account used by Nomulus. */
  public static class GSuite {
    public String domainName;
    public String outgoingEmailAddress;
    // TODO(b/279671974): remove below field after migration
    public String newOutgoingEmailAddress;
    public String replyToEmailAddress;
    public String outgoingEmailDisplayName;
    public String adminAccountEmailAddress;
    public String supportGroupEmailAddress;
    public String consoleUserGroupEmailAddress;
  }

  /** Configuration options for registry policy. */
  public static class RegistryPolicy {
    public String contactAndHostRoidSuffix;
    public String productName;
    public String customLogicFactoryClass;
    public String dnsCountQueryCoordinatorClass;
    public String greetingServerId;
    public List<String> registrarChangesNotificationEmailAddresses;
    public String defaultRegistrarWhoisServer;
    public String tmchCaMode;
    public String tmchCrlUrl;
    public String tmchMarksDbUrl;
    public String registryAdminClientId;
    public DomainExpiryAccessPeriod domainExpiryAccessPeriod;
    public String domainDropListDriveFolderId;
    public String premiumTermsExportDisclaimer;
    public String reservedTermsExportDisclaimer;
    public String rdapTos;
    public String rdapTosStaticUrl;
    public String registryName;
    public List<String> spec11WebResources;
    public boolean requireSslCertificates;
    public double sunriseDomainCreateDiscount;
    public Set<String> tieredPricingPromotionRegistrarIds;
    public Set<String> noPollMessageOnDeletionRegistrarIds;
    public int domainCreateThrottleWindowDurationSeconds;
    public int domainCreateThrottleWindowTokens;
  }

  public static class DomainExpiryAccessPeriod {
    public long totalLengthSeconds;
    public long tierLengthSeconds;
    public Map<String, BigDecimal> initialFee;
    public Map<String, BigDecimal> finalFee;
  }

  /** Configuration for Hibernate. */
  public static class Hibernate {
    public boolean allowNestedTransactions;
    public String connectionIsolation;
    public String logSqlQueries;
    public String hikariConnectionTimeout;
    public String hikariMinimumIdle;
    public String hikariMaximumPoolSize;
    public String hikariIdleTimeout;
    public int jdbcBatchSize;
    public String jdbcFetchSize;
    public int defaultBatchFetchSize;
  }

  /** Configuration for Cloud SQL. */
  public static class CloudSql {
    public String jdbcUrl;
    // TODO(05012021): remove 3 fields below after they are removed from all yaml files.
    public String username;
    public String instanceConnectionName;
    public String replicaInstanceConnectionName;
  }

  /** Configuration for Apache Beam (Cloud Dataflow). */
  public static class Beam {
    public String defaultJobRegion;
    public String highPerformanceMachineType;
    public int initialWorkerCount;
    public String stagingBucketUrl;
  }

  /** Configuration for Cloud DNS. */
  public static class CloudDns {
    public String rootUrl;
    public String servicePath;
  }

  /** Configuration for caching. */
  public static class Caching {
    public int singletonCacheRefreshSeconds;
    public int domainLabelCachingSeconds;
    public int singletonCachePersistSeconds;
    public int staticPremiumListMaxCachedEntries;
    public boolean eppResourceCachingEnabled;
    public int eppResourceCachingSeconds;
    public int eppResourceMaxCachedEntries;
    public int claimsListCachingSeconds;
  }

  /** Configuration for ICANN monthly reporting. */
  public static class IcannReporting {
    public String icannTransactionsReportingUploadUrl;
    public String icannActivityReportingUploadUrl;
  }

  /** Configuration for monthly invoices. */
  public static class Billing {
    public List<String> invoiceEmailRecipients;
    public String invoiceReplyToEmailAddress;
    public String invoiceFilePrefix;
    public String billingInvoiceOriginUrl;
  }

  /** Configuration for Registry Data Escrow (RDE). */
  public static class Rde {
    public String reportUrlPrefix;
    public String uploadUrl;
    public String sshIdentityEmailAddress;
  }

  /** Configuration for the web-based registrar console. */
  public static class RegistrarConsole {
    public String consoleIapServiceId;
    public String dumFileName;
    public String supportPhoneNumber;
    public String supportEmailAddress;
    public String technicalDocsUrl;
    public int historyQueryLimit;
    public int bulkDomainActionLimit;
  }

  /** Configuration for monitoring. */
  public static class Monitoring {
    public int stackdriverMaxQps;
    public int stackdriverMaxPointsPerRequest;
    public int writeIntervalSeconds;
    public double frontendMetricsRatio;
    public double backendMetricsRatio;
  }

  /** Configuration for EppServer. */
  public static class EppServer {
    public int port;
    public int healthCheckPort;
    public String sslPemFilename;
    public String sslPemBucket;
    public String kmsLocation;
    public String kmsKeyRing;
    public String kmsCryptoKey;
    public int maxMessageLengthBytes;
    public int headerLengthBytes;
    public int readTimeoutSeconds;
    public int preLoginReadTimeoutSeconds;
    public int maxConnectionsPerIp;
    public int maxConnectionsPerRegistrar;
    public int serverCertificateCacheSeconds;
    public Quota quota;
  }

  /** Configuration options that apply to quota management. */
  public static class Quota {

    /** Quota configuration for a specific set of users. */
    public static class QuotaGroup {
      public List<String> userId;
      public int tokenAmount;
      public int refillSeconds;
      public int batchSize;
    }

    public int refreshSeconds;
    public QuotaGroup defaultQuota;
    public List<QuotaGroup> customQuota;
  }

  /** Miscellaneous configuration that doesn't quite fit in anywhere else. */
  public static class Misc {
    public String sheetExportId;
    public boolean isEmailSendingEnabled;
    public int emailThrottleSeconds;
    public String alertRecipientEmailAddress;
    // TODO(b/279671974): remove below field after migration
    public String newAlertRecipientEmailAddress;
    public String spec11OutgoingEmailAddress;
    public List<String> spec11BccEmailAddresses;
    public int transientFailureRetries;
    public List<String> domainWatcherTlds;
    public String sessionSecret;
  }

  /** Configuration options for the registry tool. */
  public static class RegistryTool {
    public String clientId;
    public String clientSecret;
    // TODO(05012021): remove username field after it is removed from all yaml files.
    public String username;
  }

  /** Configuration for the certificate checker. */
  public static class SslCertificateValidation {
    public Map<String, Integer> maxValidityDaysSchedule;
    public long expirationWarningDays;
    public long expirationWarningIntervalDays;
    public int minimumRsaKeyLength;
    public Set<String> allowedEcdsaCurves;
    public String expirationWarningEmailBodyText;
    public String expirationWarningEmailSubjectText;
  }

  /** Configuration for dns update. */
  public static class DnsUpdate {
    public String dnsUpdateFailEmailSubjectText;
    public String dnsUpdateFailEmailBodyText;
    public String dnsUpdateFailRegistryName;
    public String registrySupportEmail;
    public String registryCcEmail;
  }

  /** Configuration for bulk pricing package compliance monitoring. */
  public static class BulkPricingPackageMonitoring {
    public String bulkPricingPackageCreateLimitEmailSubject;
    public String bulkPricingPackageCreateLimitEmailBody;
    public String bulkPricingPackageDomainLimitWarningEmailSubject;
    public String bulkPricingPackageDomainLimitWarningEmailBody;
    public String bulkPricingPackageDomainLimitUpgradeEmailSubject;
    public String bulkPricingPackageDomainLimitUpgradeEmailBody;
  }

  /** Configurations for integration with Brand Safety Alliance (BSA) API. */
  public static class Bsa {
    public String bsaChecksumAlgorithm;
    public int bsaLockLeaseExpiryMinutes;
    public int bsaDownloadIntervalMinutes;
    public int bsaMaxNopIntervalHours;
    public int bsaTxnBatchSize;
    public int domainCreateTxnCommitTimeLagSeconds;
    public int bsaValidationMaxStalenessSeconds;
    public String authUrl;
    public int authTokenExpirySeconds;
    public Map<String, String> dataUrls;
    public String orderStatusUrl;
    public String unblockableDomainsUrl;
    public String uploadUnavailableDomainsUrl;
  }

  /** Configuration for Mosapi. */
  public static class MosApi {
    public String serviceUrl;
    public String tlsCertSecretName;
    public String tlsKeySecretName;
    public String entityType;
    public List<String> tlds;
    public List<String> services;
    public int tldThreadCount;
  }

  /** Configuration for Valkey caching. */
  public static class Valkey {
    public List<String> hostsAndPorts;
  }
}
