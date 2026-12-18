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

package google.registry.networking.handler;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.networking.handler.SslInitializerTestUtils.createTrustManager;
import static google.registry.networking.handler.SslInitializerTestUtils.getEcKeyPair;
import static google.registry.networking.handler.SslInitializerTestUtils.getKeyPair;
import static google.registry.networking.handler.SslInitializerTestUtils.setUpSslChannel;
import static google.registry.networking.handler.SslInitializerTestUtils.signIntermediateCa;
import static google.registry.networking.handler.SslInitializerTestUtils.signKeyPair;
import static google.registry.networking.handler.SslInitializerTestUtils.signKeyPairWithEku;
import static google.registry.networking.handler.SslInitializerTestUtils.signKeyPairWithSans;
import static google.registry.networking.handler.SslInitializerTestUtils.verifySslException;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_HOSTNAMES_KEY;
import static google.registry.networking.handler.SslServerInitializer.CLIENT_CERTIFICATE_PROMISE_KEY;
import static google.registry.networking.handler.SslServerInitializer.formatFailureReasonForLog;
import static google.registry.networking.handler.SslServerInitializer.formatHostnamesForLog;
import static google.registry.util.DateTimeUtils.minusDays;
import static google.registry.util.DateTimeUtils.plusDays;
import static google.registry.util.X509Utils.getCertificateHash;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import google.registry.networking.module.CertificateSupplierModule.TlsCredentials;
import google.registry.testing.FakeClock;
import google.registry.util.SelfSignedCaCertificate;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.channels.ClosedChannelException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.X509TrustManager;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Unit tests for {@link SslServerInitializer}.
 *
 * <p>To validate that the handler accepts & rejects connections as expected, a test server and a
 * test client are spun up, and both connect to the {@link LocalAddress} within the JVM. This avoids
 * the overhead of routing traffic through the network layer, even if it were to go through
 * loopback. It also alleviates the need to pick a free port to use.
 *
 * <p>The local addresses used in each test method must be different, otherwise tests run in
 * parallel may interfere with each other.
 */
class SslServerInitializerTest {

  /** Fake host to test if the SSL engine gets the correct peer host. */
  private static final String SSL_HOST = "www.example.tld";

  /** Fake port to test if the SSL engine gets the correct peer port. */
  private static final int SSL_PORT = 12345;

  private static final Instant LONG_VALID_FROM = Instant.EPOCH;
  private static final Instant LONG_VALID_TO = Instant.parse("2100-01-01T00:00:00Z");

  private static SelfSignedCaCertificate sharedServerSsc;
  private static SelfSignedCaCertificate sharedRootCa;
  private static X509TrustManager sharedTrustManager;
  private static KeyPair sharedIntermediateKeyPair;
  private static X509Certificate sharedIntermediateCa;
  private static SelfSignedCaCertificate sharedUntrustedCa;
  private static KeyPair sharedClientKeyPair;
  private static SelfSignedCaCertificate sharedEcRootCa;
  private static X509TrustManager sharedEcTrustManager;
  private static KeyPair sharedEcClientKeyPair;

  @BeforeAll
  static void setUpSharedFixtures() throws Exception {
    sharedServerSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    sharedRootCa = SelfSignedCaCertificate.create("root-ca.tld", LONG_VALID_FROM, LONG_VALID_TO);
    sharedTrustManager = createTrustManager(sharedRootCa.cert());
    sharedIntermediateKeyPair = getKeyPair();
    sharedIntermediateCa =
        signIntermediateCa(
            sharedRootCa,
            sharedIntermediateKeyPair,
            "intermediate-ca.tld",
            LONG_VALID_FROM,
            LONG_VALID_TO);
    sharedUntrustedCa =
        SelfSignedCaCertificate.create("untrusted-ca.tld", LONG_VALID_FROM, LONG_VALID_TO);
    sharedClientKeyPair = getKeyPair();
    sharedEcRootCa =
        SelfSignedCaCertificate.create(
            getEcKeyPair(), "ec-root-ca.tld", LONG_VALID_FROM, LONG_VALID_TO);
    sharedEcTrustManager = createTrustManager(sharedEcRootCa.cert());
    sharedEcClientKeyPair = getEcKeyPair();
  }

  @RegisterExtension NettyExtension nettyExtension = new NettyExtension();

  @SuppressWarnings("unused")
  static Stream<Arguments> provideTestCombinations() {
    Stream.Builder<Arguments> args = Stream.builder();
    // We do our best effort to test all available SSL providers.
    args.add(Arguments.of(SslProvider.JDK));
    if (OpenSsl.isAvailable()) {
      args.add(Arguments.of(SslProvider.OPENSSL));
    }
    return args.build();
  }

  private ChannelHandler getServerHandler(
      boolean requireClientCert,
      boolean validateClientCert,
      SslProvider sslProvider,
      PrivateKey privateKey,
      X509Certificate... certificates) {
    return new SslServerInitializer<LocalChannel>(
        requireClientCert,
        validateClientCert,
        sslProvider,
        Suppliers.ofInstance(new TlsCredentials(privateKey, ImmutableList.copyOf(certificates))));
  }

  private ChannelHandler getClientHandler(
      SslProvider sslProvider,
      X509Certificate trustedCertificate,
      PrivateKey privateKey,
      X509Certificate[] certificates,
      String protocol,
      List<String> cipher) {
    return new ChannelInitializer<LocalChannel>() {
      @Override
      protected void initChannel(LocalChannel ch) throws Exception {
        SslContextBuilder sslContextBuilder =
            SslContextBuilder.forClient()
                .trustManager(trustedCertificate)
                .sslProvider(sslProvider)
                .ciphers(cipher);
        if (protocol != null) {
          sslContextBuilder.protocols(protocol);
        }
        if (privateKey != null && certificates != null && certificates.length > 0) {
          sslContextBuilder.keyManager(privateKey, certificates);
        }
        SslHandler sslHandler =
            sslContextBuilder.build().newHandler(ch.alloc(), SSL_HOST, SSL_PORT);

        // Enable hostname verification.
        SSLEngine sslEngine = sslHandler.engine();
        SSLParameters sslParameters = sslEngine.getSSLParameters();
        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
        sslEngine.setSSLParameters(sslParameters);

        ch.pipeline().addLast(sslHandler);
      }
    };
  }

  private ChannelHandler getClientHandler(
      SslProvider sslProvider,
      X509Certificate trustedCertificate,
      PrivateKey privateKey,
      X509Certificate certificate,
      String protocol,
      List<String> cipher) {
    return getClientHandler(
        sslProvider,
        trustedCertificate,
        privateKey,
        certificate == null ? null : new X509Certificate[] {certificate},
        protocol,
        cipher);
  }

  private ChannelHandler getClientHandler(
      SslProvider sslProvider,
      X509Certificate trustedCertificate,
      PrivateKey privateKey,
      X509Certificate certificate) {
    return getClientHandler(sslProvider, trustedCertificate, privateKey, certificate, null, null);
  }

  private ChannelHandler getClientHandlerWithChain(
      SslProvider sslProvider,
      X509Certificate trustedCertificate,
      PrivateKey privateKey,
      X509Certificate... certificates) {
    return getClientHandler(sslProvider, trustedCertificate, privateKey, certificates, null, null);
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_swappedInitializerWithSslHandler(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate ssc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    SslServerInitializer<EmbeddedChannel> sslServerInitializer =
        new SslServerInitializer<>(
            true,
            false,
            sslProvider,
            Suppliers.ofInstance(new TlsCredentials(ssc.key(), ImmutableList.of(ssc.cert()))));
    EmbeddedChannel channel = new EmbeddedChannel();
    ChannelPipeline pipeline = channel.pipeline();
    pipeline.addLast(sslServerInitializer);
    ChannelHandler firstHandler = pipeline.first();
    assertThat(firstHandler.getClass()).isEqualTo(SslHandler.class);
    SslHandler sslHandler = (SslHandler) firstHandler;
    assertThat(sslHandler.engine().getNeedClientAuth()).isTrue();
    assertThat(channel.isActive()).isTrue();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_cachesSslContextAndRebuildsOnAtomicRotation(SslProvider sslProvider)
      throws Exception {
    SelfSignedCaCertificate ssc1 = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    SelfSignedCaCertificate ssc2 = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    AtomicReference<TlsCredentials> credentialsRef =
        new AtomicReference<>(new TlsCredentials(ssc1.key(), ImmutableList.of(ssc1.cert())));
    SslServerInitializer<EmbeddedChannel> initializer =
        new SslServerInitializer<>(true, false, sslProvider, credentialsRef::get);

    EmbeddedChannel channel1 = new EmbeddedChannel(initializer);
    SslContext firstContext = initializer.getOrBuildSslContext();
    EmbeddedChannel channel2 = new EmbeddedChannel(initializer);
    SslContext reusedContext = initializer.getOrBuildSslContext();
    assertThat(reusedContext).isSameInstanceAs(firstContext);

    credentialsRef.set(new TlsCredentials(ssc2.key(), ImmutableList.of(ssc2.cert())));
    EmbeddedChannel channel3 = new EmbeddedChannel(initializer);
    SslContext rotatedContext = initializer.getOrBuildSslContext();
    assertThat(rotatedContext).isNotSameInstanceAs(firstContext);
    assertThat(initializer.getOrBuildSslContext()).isSameInstanceAs(rotatedContext);

    channel1.finishAndReleaseAll();
    channel2.finishAndReleaseAll();
    channel3.finishAndReleaseAll();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_reusesCachedSslContextForReparsedIdenticalPem(SslProvider sslProvider)
      throws Exception {
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
      Security.addProvider(new BouncyCastleProvider());
    }
    SelfSignedCaCertificate caSsc = SelfSignedCaCertificate.create(new FakeClock());
    KeyPair keyPair = getKeyPair();
    X509Certificate serverCert = signKeyPair(caSsc, keyPair, SSL_HOST);
    byte[] pemBytes = encodePem(serverCert, caSsc.cert(), keyPair.getPrivate());

    TlsCredentials firstCredentials = parsePemCredentials(pemBytes);
    TlsCredentials secondCredentials = parsePemCredentials(pemBytes);
    assertThat(firstCredentials).isNotSameInstanceAs(secondCredentials);
    assertThat(firstCredentials.privateKey()).isNotSameInstanceAs(secondCredentials.privateKey());
    assertThat(firstCredentials.certificates().get(0))
        .isNotSameInstanceAs(secondCredentials.certificates().get(0));
    assertThat(firstCredentials).isEqualTo(secondCredentials);

    AtomicReference<TlsCredentials> credentialsRef = new AtomicReference<>(firstCredentials);
    SslServerInitializer<EmbeddedChannel> initializer =
        new SslServerInitializer<>(true, false, sslProvider, credentialsRef::get);

    SslContext firstContext = initializer.getOrBuildSslContext();
    credentialsRef.set(secondCredentials);
    SslContext secondContext = initializer.getOrBuildSslContext();
    assertThat(secondContext).isSameInstanceAs(firstContext);
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_staleCredentialReadDoesNotOverwriteRotatedSslContext(SslProvider sslProvider)
      throws Exception {
    SelfSignedCaCertificate ssc1 = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    SelfSignedCaCertificate ssc2 = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    TlsCredentials credsV1 = new TlsCredentials(ssc1.key(), ImmutableList.of(ssc1.cert()));
    TlsCredentials credsV2 = new TlsCredentials(ssc2.key(), ImmutableList.of(ssc2.cert()));

    CountDownLatch threadBInsideLock = new CountDownLatch(1);
    CountDownLatch threadAReadStaleV1 = new CountDownLatch(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicInteger threadBCalls = new AtomicInteger();
    AtomicInteger threadACalls = new AtomicInteger();

    SslServerInitializer<EmbeddedChannel> initializer =
        new SslServerInitializer<>(
            true,
            false,
            sslProvider,
            () -> {
              if (Thread.currentThread() == threadBRef.get()) {
                if (threadBCalls.incrementAndGet() == 2) {
                  // Thread B now holds synchronized (this); let Thread A read stale V1 outside
                  // the monitor and block waiting to enter synchronized (this).
                  threadBInsideLock.countDown();
                  try {
                    if (!threadAReadStaleV1.await(5, TimeUnit.SECONDS)) {
                      throw new IllegalStateException("Timed out waiting for Thread A fast read");
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for Thread A", e);
                  }
                }
                return credsV2;
              }
              if (threadACalls.getAndIncrement() == 0) {
                // Thread A reads stale V1 before entering synchronized (this).
                threadAReadStaleV1.countDown();
                return credsV1;
              }
              // Thread A re-reads inside synchronized (this) and observes rotated V2.
              return credsV2;
            });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<SslContext> futureB =
          executor.submit(
              () -> {
                threadBRef.set(Thread.currentThread());
                return initializer.getOrBuildSslContext();
              });
      assertThat(threadBInsideLock.await(5, TimeUnit.SECONDS)).isTrue();

      Future<SslContext> futureA = executor.submit(initializer::getOrBuildSslContext);

      SslContext contextB = futureB.get(10, TimeUnit.SECONDS);
      SslContext contextA = futureA.get(10, TimeUnit.SECONDS);
      assertThat(contextA).isSameInstanceAs(contextB);
      assertThat(initializer.getOrBuildSslContext()).isSameInstanceAs(contextB);
    } finally {
      executor.shutdownNow();
    }
  }

  private static byte[] encodePem(Object... objects) throws Exception {
    ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
    try (JcaPEMWriter pemWriter = new JcaPEMWriter(new OutputStreamWriter(outputStream, UTF_8))) {
      for (Object object : objects) {
        pemWriter.writeObject(object);
      }
    }
    return outputStream.toByteArray();
  }

  private static TlsCredentials parsePemCredentials(byte[] pemBytes) throws Exception {
    JcaPEMKeyConverter keyConverter =
        new JcaPEMKeyConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
    JcaX509CertificateConverter certConverter =
        new JcaX509CertificateConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
    PrivateKey privateKey = null;
    ImmutableList.Builder<X509Certificate> certs = ImmutableList.builder();
    try (PEMParser pemParser =
        new PEMParser(new InputStreamReader(new ByteArrayInputStream(pemBytes), UTF_8))) {
      Object obj;
      while ((obj = pemParser.readObject()) != null) {
        if (obj instanceof PEMKeyPair keyPair) {
          privateKey = keyConverter.getKeyPair(keyPair).getPrivate();
        } else if (obj instanceof PrivateKeyInfo keyInfo) {
          privateKey = keyConverter.getPrivateKey(keyInfo);
        } else if (obj instanceof X509CertificateHolder certHolder) {
          certs.add(certConverter.getCertificate(certHolder));
        }
      }
    }
    return new TlsCredentials(privateKey, certs.build());
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_trustAnyClientCert(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("TRUST_ANY_CLIENT_CERT_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(true, false, sslProvider, serverSsc.key(), serverSsc.cert()));
    SelfSignedCaCertificate clientSsc = SelfSignedCaCertificate.create(new FakeClock());
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(sslProvider, serverSsc.cert(), clientSsc.key(), clientSsc.cert()));

    SSLSession sslSession = setUpSslChannel(nettyExtension.getClientChannel(), serverSsc.cert());
    nettyExtension.assertThatMessagesWork();

    // Verify that the SSL session gets the client cert. Note that this SslSession is for the client
    // channel, therefore its local certificates are the remote certificates of the SslSession for
    // the server channel, and vice versa.
    assertThat(sslSession.getLocalCertificates()).asList().containsExactly(clientSsc.cert());
    assertThat(sslSession.getPeerCertificates()).asList().containsExactly(serverSsc.cert());
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_cipherNotAccepted(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("CIPHER_NOT_ACCEPTED_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress, getServerHandler(true, true, sslProvider, serverSsc.key(), serverSsc.cert()));
    SelfSignedCaCertificate clientSsc =
        SelfSignedCaCertificate.create(
            "CLIENT", minusDays(Instant.now(), 2), plusDays(Instant.now(), 1));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            serverSsc.cert(),
            clientSsc.key(),
            clientSsc.cert(),
            "TLSv1.2",
            Collections.singletonList("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA")));

    verifySslException(
        nettyExtension.getServerChannel(),
        channel -> channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get(),
        SSLHandshakeException.class);
    Channel serverChannel = nettyExtension.getServerChannel();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isNull();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isNull();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_someCiphersNotAccepted(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("SOME_CIPHERS_NOT_ACCEPTED_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        new SslServerInitializer<LocalChannel>(
            true,
            true,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(serverSsc.key(), ImmutableList.of(serverSsc.cert())))));
    SelfSignedCaCertificate clientSsc =
        SelfSignedCaCertificate.create(
            "CLIENT", minusDays(Instant.now(), 2), plusDays(Instant.now(), 1));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            serverSsc.cert(),
            clientSsc.key(),
            clientSsc.cert(),
            "TLSv1.2",
            ImmutableList.of(
                "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", // Only accepted cipher
                "TLS_RSA_WITH_AES_256_CBC_SHA")));

    SSLSession sslSession = setUpSslChannel(nettyExtension.getClientChannel(), serverSsc.cert());
    nettyExtension.assertThatMessagesWork();

    assertThat(sslSession.getLocalCertificates()).asList().containsExactly(clientSsc.cert());
    assertThat(sslSession.getPeerCertificates()).asList().containsExactly(serverSsc.cert());
    assertThat(sslSession.getCipherSuite()).isEqualTo("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_protocolNotAccepted(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("PROTOCOL_NOT_ACCEPTED_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress, getServerHandler(true, true, sslProvider, serverSsc.key(), serverSsc.cert()));
    SelfSignedCaCertificate clientSsc =
        SelfSignedCaCertificate.create(
            "CLIENT", minusDays(Instant.now(), 2), plusDays(Instant.now(), 1));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider, serverSsc.cert(), clientSsc.key(), clientSsc.cert(), "TLSv1.1", null));

    // In JDK v11.0.11 and above, TLS 1.1 is not supported anymore, in which case attempting to
    // connect with TLS 1.1 results in a ClosedChannelException instead of a SSLHandShakeException.
    // See https://www.oracle.com/java/technologies/javase/11-0-11-relnotes.html#JDK-8202343
    Class<? extends Exception> rootCause =
        sslProvider == SslProvider.JDK
            ? ClosedChannelException.class
            : SSLHandshakeException.class;

    verifySslException(
        nettyExtension.getServerChannel(),
        channel -> channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get(),
        rootCause);
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_clientCertExpired(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("CLIENT_CERT_EXPIRED_" + sslProvider);

    // Capture SslHandler and check session validity when the certificate promise completes, before
    // channel.close() deregisters the channel and removes handlers from the pipeline.
    CompletableFuture<Boolean> serverSessionValid = new CompletableFuture<>();
    ChannelHandler sessionObserver =
        new ChannelInboundHandlerAdapter() {
          @Override
          public void channelActive(ChannelHandlerContext ctx) throws Exception {
            SslHandler sslHandler = ctx.pipeline().get(SslHandler.class);
            ctx.channel()
                .attr(CLIENT_CERTIFICATE_PROMISE_KEY)
                .get()
                .addListener(
                    future -> {
                      try {
                        serverSessionValid.complete(sslHandler.engine().getSession().isValid());
                      } catch (RuntimeException e) {
                        serverSessionValid.completeExceptionally(e);
                      }
                    });
            super.channelActive(ctx);
          }
        };
    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(true, true, sslProvider, serverSsc.key(), serverSsc.cert()),
        sessionObserver);
    SelfSignedCaCertificate clientSsc =
        SelfSignedCaCertificate.create(
            "CLIENT", minusDays(Instant.now(), 2), minusDays(Instant.now(), 1));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(sslProvider, serverSsc.cert(), clientSsc.key(), clientSsc.cert()));

    verifySslException(
        nettyExtension.getServerChannel(),
        channel -> channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get(),
        CertificateExpiredException.class);
    // Even rejected handshakes must invalidate the server-side session so it cannot be resumed.
    assertThat(serverSessionValid.get(10, TimeUnit.SECONDS)).isFalse();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_clientCertNotYetValid(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("CLIENT_CERT_EXPIRED_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress, getServerHandler(true, true, sslProvider, serverSsc.key(), serverSsc.cert()));
    SelfSignedCaCertificate clientSsc =
        SelfSignedCaCertificate.create(
            "CLIENT", plusDays(Instant.now(), 1), plusDays(Instant.now(), 2));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(sslProvider, serverSsc.cert(), clientSsc.key(), clientSsc.cert()));

    verifySslException(
        nettyExtension.getServerChannel(),
        channel -> channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get(),
        CertificateNotYetValidException.class);
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_doesNotRequireClientCert(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("DOES_NOT_REQUIRE_CLIENT_CERT_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(false, false, sslProvider, serverSsc.key(), serverSsc.cert()));
    nettyExtension.setUpClient(
        localAddress, getClientHandler(sslProvider, serverSsc.cert(), null, null));

    SSLSession sslSession = setUpSslChannel(nettyExtension.getClientChannel(), serverSsc.cert());
    nettyExtension.assertThatMessagesWork();

    // Verify that the SSL session does not contain any client cert. Note that this SslSession is
    // for the client channel, therefore its local certificates are the remote certificates of the
    // SslSession for the server channel, and vice versa.
    assertThat(sslSession.getLocalCertificates()).isNull();
    assertThat(sslSession.getPeerCertificates()).asList().containsExactly(serverSsc.cert());
    Channel serverChannel = nettyExtension.getServerChannel();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isNull();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isNull();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_CertSignedByOtherCa(SslProvider sslProvider) throws Exception {
    // The self-signed cert of the CA.
    SelfSignedCaCertificate caSsc = SelfSignedCaCertificate.create(new FakeClock());
    KeyPair keyPair = getKeyPair();
    X509Certificate serverCert = signKeyPair(caSsc, keyPair, SSL_HOST);
    LocalAddress localAddress = new LocalAddress("CERT_SIGNED_BY_OTHER_CA_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(
            true,
            false,
            sslProvider,
            keyPair.getPrivate(),
            // Serving both the server cert, and the CA cert
            serverCert,
            caSsc.cert()));
    SelfSignedCaCertificate clientSsc = SelfSignedCaCertificate.create(new FakeClock());
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            // Client trusts the CA cert
            caSsc.cert(),
            clientSsc.key(),
            clientSsc.cert()));

    SSLSession sslSession =
        setUpSslChannel(nettyExtension.getClientChannel(), serverCert, caSsc.cert());
    nettyExtension.assertThatMessagesWork();

    assertThat(sslSession.getLocalCertificates()).asList().containsExactly(clientSsc.cert());
    assertThat(sslSession.getPeerCertificates())
        .asList()
        .containsExactly(serverCert, caSsc.cert())
        .inOrder();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_requireClientCertificate(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc = SelfSignedCaCertificate.create(SSL_HOST, new FakeClock());
    LocalAddress localAddress = new LocalAddress("REQUIRE_CLIENT_CERT_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(true, false, sslProvider, serverSsc.key(), serverSsc.cert()));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            serverSsc.cert(),
            // No client cert/private key used.
            null,
            null));

    // When the server rejects the client during handshake due to lack of client certificate, both
    // should throw exceptions.
    nettyExtension.assertThatServerRootCause().isInstanceOf(SSLHandshakeException.class);
    nettyExtension.assertThatClientRootCause().isInstanceOf(SSLException.class);
    assertThat(nettyExtension.getClientChannel().isActive()).isFalse();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_wrongHostnameInCertificate(SslProvider sslProvider) throws Exception {
    SelfSignedCaCertificate serverSsc =
        SelfSignedCaCertificate.create("wrong.com", new FakeClock());
    LocalAddress localAddress = new LocalAddress("WRONG_HOSTNAME_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        getServerHandler(true, false, sslProvider, serverSsc.key(), serverSsc.cert()));
    SelfSignedCaCertificate clientSsc = SelfSignedCaCertificate.create(new FakeClock());
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(sslProvider, serverSsc.cert(), clientSsc.key(), clientSsc.cert()));

    // When the client rejects the server cert due to the wrong hostname, both the server and the
    // client throw exceptions.
    nettyExtension.assertThatClientRootCause().isInstanceOf(CertificateException.class);
    nettyExtension.assertThatClientRootCause().hasMessageThat().contains(SSL_HOST);
    nettyExtension.assertThatServerRootCause().isInstanceOf(SSLException.class);
    assertThat(nettyExtension.getClientChannel().isActive()).isFalse();
  }

  private Channel connectMutualTls(
      String addressPrefix,
      SslProvider sslProvider,
      boolean validateClientCert,
      Optional<X509TrustManager> trustManager,
      PrivateKey clientKey,
      X509Certificate... clientChain)
      throws Exception {
    return connectMutualTls(
        addressPrefix,
        sslProvider,
        new SslServerInitializer<LocalChannel>(
            true,
            validateClientCert,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(
                    sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
            trustManager),
        null,
        clientKey,
        clientChain);
  }

  private Channel connectMutualTls(
      String addressPrefix,
      SslProvider sslProvider,
      SslServerInitializer<LocalChannel> serverInitializer,
      ChannelHandler extraServerHandler,
      PrivateKey clientKey,
      X509Certificate... clientChain)
      throws Exception {
    LocalAddress localAddress = new LocalAddress(addressPrefix + "_" + sslProvider);
    if (extraServerHandler != null) {
      nettyExtension.setUpServer(localAddress, serverInitializer, extraServerHandler);
    } else {
      nettyExtension.setUpServer(localAddress, serverInitializer);
    }
    nettyExtension.setUpClient(
        localAddress,
        getClientHandlerWithChain(sslProvider, sharedServerSsc.cert(), clientKey, clientChain));
    setUpSslChannel(nettyExtension.getClientChannel(), sharedServerSsc.cert());
    nettyExtension.assertThatMessagesWork();
    return nettyExtension.getServerChannel();
  }

  private static Handler captureSslInfoLogs(List<String> loggedMessages, String expectedCertHash) {
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage() != null
                && record.getMessage().contains("--SSL Information--")
                && record.getMessage().contains("Client Certificate Hash: " + expectedCertHash)) {
              loggedMessages.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger.getLogger(SslServerInitializer.class.getName()).addHandler(handler);
    return handler;
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_clientCertSignedByTrustedCaWithDnsSans(SslProvider sslProvider)
      throws Exception {
    X509Certificate clientCert =
        signKeyPairWithSans(
            sharedRootCa,
            sharedClientKeyPair,
            "Ignored.CommonName.TLD",
            "EPP1.Example.TLD",
            "epp1.example.tld",
            "*.Sub.Example.TLD",
            "epp2.example.tld");

    AtomicReference<Boolean> validatedInListener = new AtomicReference<>();
    AtomicReference<ImmutableList<String>> hostnamesInListener = new AtomicReference<>();
    CountDownLatch listenerFired = new CountDownLatch(1);
    ChannelHandler promiseObserver =
        new ChannelInboundHandlerAdapter() {
          @Override
          public void channelActive(ChannelHandlerContext ctx) throws Exception {
            ctx.channel()
                .attr(CLIENT_CERTIFICATE_PROMISE_KEY)
                .get()
                .addListener(
                    future -> {
                      validatedInListener.set(
                          ctx.channel().attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get());
                      hostnamesInListener.set(
                          ctx.channel().attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get());
                      listenerFired.countDown();
                    });
            super.channelActive(ctx);
          }
        };

    List<String> sslInfoLogs = new CopyOnWriteArrayList<>();
    Handler logHandler = captureSslInfoLogs(sslInfoLogs, getCertificateHash(clientCert));
    try {
      Channel serverChannel =
          connectMutualTls(
              "TRUSTED_CA_WITH_SANS",
              sslProvider,
              new SslServerInitializer<LocalChannel>(
                  true,
                  true,
                  sslProvider,
                  Suppliers.ofInstance(
                      new TlsCredentials(
                          sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
                  Optional.of(sharedTrustManager)),
              promiseObserver,
              sharedClientKeyPair.getPrivate(),
              clientCert);

      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
          .isEqualTo(clientCert);
      assertThat(listenerFired.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(validatedInListener.get()).isTrue();
      assertThat(hostnamesInListener.get())
          .containsExactly("epp1.example.tld", "epp2.example.tld")
          .inOrder();
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isTrue();
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get())
          .containsExactly("epp1.example.tld", "epp2.example.tld")
          .inOrder();
      assertThat(sslInfoLogs).hasSize(1);
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Chain Validated: true");
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Chain Failure Reason: none");
      assertThat(sslInfoLogs.get(0))
          .contains("Client Certificate Hostnames: [epp1.example.tld, epp2.example.tld]");
    } finally {
      Logger.getLogger(SslServerInitializer.class.getName()).removeHandler(logHandler);
    }
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_clientCertThreeTierChainWithIntermediateCa(SslProvider sslProvider)
      throws Exception {
    X509Certificate clientCert =
        signKeyPair(
            sharedIntermediateKeyPair.getPrivate(),
            sharedIntermediateCa,
            sharedClientKeyPair,
            "Ignored.CN.TLD",
            LONG_VALID_FROM,
            LONG_VALID_TO,
            "epp.three-tier.example");

    Channel serverChannel =
        connectMutualTls(
            "THREE_TIER_CHAIN",
            sslProvider,
            false,
            Optional.of(sharedTrustManager),
            sharedClientKeyPair.getPrivate(),
            clientCert,
            sharedIntermediateCa);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(clientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isTrue();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get())
        .containsExactly("epp.three-tier.example");
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_clientCertThreeTierChain_tls12(SslProvider sslProvider) throws Exception {
    X509Certificate clientCert =
        signKeyPair(
            sharedIntermediateKeyPair.getPrivate(),
            sharedIntermediateCa,
            sharedClientKeyPair,
            "Ignored.CN.TLD",
            LONG_VALID_FROM,
            LONG_VALID_TO,
            "epp.three-tier-tls12.example");

    LocalAddress localAddress = new LocalAddress("THREE_TIER_CHAIN_TLS12_" + sslProvider);
    nettyExtension.setUpServer(
        localAddress,
        new SslServerInitializer<LocalChannel>(
            true,
            true,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(
                    sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
            Optional.of(sharedTrustManager)));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            sharedServerSsc.cert(),
            sharedClientKeyPair.getPrivate(),
            new X509Certificate[] {clientCert, sharedIntermediateCa},
            "TLSv1.2",
            null));

    SSLSession sslSession =
        setUpSslChannel(nettyExtension.getClientChannel(), sharedServerSsc.cert());
    nettyExtension.assertThatMessagesWork();

    Channel serverChannel = nettyExtension.getServerChannel();
    assertThat(sslSession.getProtocol()).isEqualTo("TLSv1.2");
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(clientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isTrue();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get())
        .containsExactly("epp.three-tier-tls12.example");
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_throwingTrustManager_failsClosedWithChainValidatedFalse(SslProvider sslProvider)
      throws Exception {
    X509Certificate clientCert =
        signKeyPairWithSans(
            sharedRootCa, sharedClientKeyPair, "ignored.cn.example", "epp.throwing-tm.example");
    X509TrustManager throwingTrustManager =
        new X509TrustManager() {
          @Override
          public void checkClientTrusted(X509Certificate[] chain, String authType) {
            throw new RuntimeException("simulated client trust failure");
          }

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String authType) {
            throw new RuntimeException("simulated server trust failure");
          }

          @Override
          public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
          }
        };

    Channel serverChannel =
        connectMutualTls(
            "THROWING_TRUST_MANAGER",
            sslProvider,
            true,
            Optional.of(throwingTrustManager),
            sharedClientKeyPair.getPrivate(),
            clientCert);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(clientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isFalse();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_outerCatchClosesChannelWhenPromiseAlreadyCompleted(SslProvider sslProvider)
      throws Exception {
    X509Certificate clientCert =
        signKeyPairWithSans(
            sharedRootCa, sharedClientKeyPair, "ignored.cn.example", "epp.outer-catch.example");
    CompletableFuture<Channel> serverChannelFuture = new CompletableFuture<>();
    ChannelHandler promiseCanceler =
        new ChannelInboundHandlerAdapter() {
          @Override
          public void channelActive(ChannelHandlerContext ctx) throws Exception {
            ctx.channel().attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().cancel(false);
            serverChannelFuture.complete(ctx.channel());
            super.channelActive(ctx);
          }
        };

    List<String> warningLogs = new CopyOnWriteArrayList<>();
    Handler logHandler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getMessage() != null
                && record.getMessage().contains("Failed to inspect client certificate.")) {
              warningLogs.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger.getLogger(SslServerInitializer.class.getName()).addHandler(logHandler);
    try {
      LocalAddress localAddress = new LocalAddress("OUTER_CATCH_" + sslProvider);
      nettyExtension.setUpServer(
          localAddress,
          new SslServerInitializer<LocalChannel>(
              true,
              true,
              sslProvider,
              Suppliers.ofInstance(
                  new TlsCredentials(
                      sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
              Optional.of(sharedTrustManager)),
          promiseCanceler);
      nettyExtension.setUpClient(
          localAddress,
          getClientHandlerWithChain(
              sslProvider, sharedServerSsc.cert(), sharedClientKeyPair.getPrivate(), clientCert));

      Channel serverChannel = serverChannelFuture.get(10, TimeUnit.SECONDS);
      assertThat(serverChannel.closeFuture().await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(serverChannel.isActive()).isFalse();
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().isCancelled()).isTrue();
      assertThat(warningLogs).isNotEmpty();
    } finally {
      Logger.getLogger(SslServerInitializer.class.getName()).removeHandler(logHandler);
    }
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_concurrentClientsOnSharedSharableInitializer(SslProvider sslProvider)
      throws Exception {
    X509Certificate trustedCert1 =
        signKeyPairWithSans(
            sharedRootCa, sharedClientKeyPair, "ignored.cn.example", "epp1.concurrent.example");
    X509Certificate trustedCert2 =
        signKeyPairWithSans(
            sharedRootCa, sharedClientKeyPair, "ignored.cn.example", "epp2.concurrent.example");
    X509Certificate threeTierCert =
        signKeyPair(
            sharedIntermediateKeyPair.getPrivate(),
            sharedIntermediateCa,
            sharedClientKeyPair,
            "ignored.cn.example",
            LONG_VALID_FROM,
            LONG_VALID_TO,
            "epp3.concurrent.example");
    X509Certificate untrustedCert =
        signKeyPairWithSans(
            sharedUntrustedCa, sharedClientKeyPair, "ignored.cn.example", "epp4.untrusted.example");

    record ObservedClient(boolean chainValidated, ImmutableList<String> hostnames) {}

    SslServerInitializer<LocalChannel> sharedInitializer =
        new SslServerInitializer<>(
            true,
            true,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(
                    sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
            Optional.of(sharedTrustManager));

    Map<String, ObservedClient> observedByHash = new ConcurrentHashMap<>();
    CountDownLatch allRecorded = new CountDownLatch(4);
    LocalAddress localAddress = new LocalAddress("CONCURRENT_SHARABLE_" + sslProvider);
    EventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(4);
    ImmutableList.Builder<Channel> channelsToClose = ImmutableList.builder();
    try {
      Supplier<ChannelHandler> recorderFactory =
          () ->
              new ChannelInboundHandlerAdapter() {
                @Override
                public void channelActive(ChannelHandlerContext ctx) throws Exception {
                  Channel ch = ctx.channel();
                  ch.attr(CLIENT_CERTIFICATE_PROMISE_KEY)
                      .get()
                      .addListener(
                          future -> {
                            if (future.isSuccess()) {
                              X509Certificate cert = (X509Certificate) future.getNow();
                              observedByHash.put(
                                  getCertificateHash(cert),
                                  new ObservedClient(
                                      ch.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get(),
                                      ch.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()));
                              allRecorded.countDown();
                            }
                          });
                  super.channelActive(ctx);
                }
              };
      Channel serverChannel =
          new ServerBootstrap()
              .group(eventLoopGroup)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.pipeline().addLast(sharedInitializer, recorderFactory.get());
                    }
                  })
              .bind(localAddress)
              .syncUninterruptibly()
              .channel();
      channelsToClose.add(serverChannel);

      ImmutableList<X509Certificate[]> clientChains =
          ImmutableList.of(
              new X509Certificate[] {trustedCert1},
              new X509Certificate[] {trustedCert2},
              new X509Certificate[] {threeTierCert, sharedIntermediateCa},
              new X509Certificate[] {untrustedCert});

      ImmutableList<Channel> clientChannels =
          clientChains.stream()
              .map(
                  chain -> {
                    Channel clientChannel =
                        new Bootstrap()
                            .group(eventLoopGroup)
                            .channel(LocalChannel.class)
                            .handler(
                                getClientHandlerWithChain(
                                    sslProvider,
                                    sharedServerSsc.cert(),
                                    sharedClientKeyPair.getPrivate(),
                                    chain))
                            .connect(localAddress)
                            .syncUninterruptibly()
                            .channel();
                    channelsToClose.add(clientChannel);
                    return clientChannel;
                  })
              .collect(toImmutableList());

      for (Channel clientChannel : clientChannels) {
        clientChannel.pipeline().get(SslHandler.class).handshakeFuture().get(10, TimeUnit.SECONDS);
      }
      assertThat(allRecorded.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(observedByHash)
          .containsExactly(
              getCertificateHash(trustedCert1),
              new ObservedClient(true, ImmutableList.of("epp1.concurrent.example")),
              getCertificateHash(trustedCert2),
              new ObservedClient(true, ImmutableList.of("epp2.concurrent.example")),
              getCertificateHash(threeTierCert),
              new ObservedClient(true, ImmutableList.of("epp3.concurrent.example")),
              getCertificateHash(untrustedCert),
              new ObservedClient(false, ImmutableList.of()));
    } finally {
      for (Channel ch : channelsToClose.build()) {
        ch.close().syncUninterruptibly();
      }
      eventLoopGroup.shutdownGracefully().syncUninterruptibly();
    }
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_missingIntermediateCa_chainValidatedFalseAndEmptyHostnames(
      SslProvider sslProvider) throws Exception {
    X509Certificate clientCert =
        signKeyPair(
            sharedIntermediateKeyPair.getPrivate(),
            sharedIntermediateCa,
            sharedClientKeyPair,
            "epp.missing-inter.example",
            LONG_VALID_FROM,
            LONG_VALID_TO,
            "epp.missing-inter.example");

    // Client sends leaf only, omitting the required intermediate CA.
    Channel serverChannel =
        connectMutualTls(
            "MISSING_INTERMEDIATE_CA",
            sslProvider,
            true,
            Optional.of(sharedTrustManager),
            sharedClientKeyPair.getPrivate(),
            clientCert);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(clientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isFalse();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_untrustedClientCert_stillSucceedsHandshakeWithEmptyHostnames(
      SslProvider sslProvider) throws Exception {
    // Use the public 4-arg constructor (default JVM truststore) with an untrusted non-CA leaf so
    // handshake stays open for legacy fingerprint-pinned certs while chain validation fails.
    X509Certificate untrustedLeafCert =
        signKeyPairWithSans(
            sharedUntrustedCa, sharedClientKeyPair, "EPP.Untrusted.TLD", "epp.untrusted.tld");

    List<String> sslInfoLogs = new CopyOnWriteArrayList<>();
    Handler logHandler = captureSslInfoLogs(sslInfoLogs, getCertificateHash(untrustedLeafCert));
    try {
      Channel serverChannel =
          connectMutualTls(
              "UNTRUSTED_CLIENT_EMPTY_HOSTNAMES",
              sslProvider,
              new SslServerInitializer<LocalChannel>(
                  true,
                  true,
                  sslProvider,
                  Suppliers.ofInstance(
                      new TlsCredentials(
                          sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert())))),
              null,
              sharedClientKeyPair.getPrivate(),
              untrustedLeafCert);

      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
          .isEqualTo(untrustedLeafCert);
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isFalse();
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isEmpty();
      assertThat(sslInfoLogs).hasSize(1);
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Chain Validated: false");
      assertThat(sslInfoLogs.get(0)).contains("PKIX path building failed");
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Hostnames: []");
    } finally {
      Logger.getLogger(SslServerInitializer.class.getName()).removeHandler(logHandler);
    }
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_ecdsaClientCertSignedByTrustedCa(SslProvider sslProvider) throws Exception {
    X509Certificate ecClientCert =
        signKeyPairWithSans(
            sharedEcRootCa, sharedEcClientKeyPair, "ignored.cn.example", "epp.ecdsa.example");

    Channel serverChannel =
        connectMutualTls(
            "ECDSA_TRUSTED_CA",
            sslProvider,
            false,
            Optional.of(sharedEcTrustManager),
            sharedEcClientKeyPair.getPrivate(),
            ecClientCert);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(ecClientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isTrue();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get())
        .containsExactly("epp.ecdsa.example");
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_expiredClientCertWhenValidationDisabled_chainValidatedFalse(
      SslProvider sslProvider) throws Exception {
    X509Certificate expiredClientCert =
        signKeyPair(
            sharedRootCa,
            sharedClientKeyPair,
            "epp.expired.example",
            Instant.parse("2000-01-01T00:00:00Z"),
            Instant.parse("2000-01-02T00:00:00Z"),
            "epp.expired.example");

    Channel serverChannel =
        connectMutualTls(
            "EXPIRED_CLIENT_NO_VALIDATE",
            sslProvider,
            false,
            Optional.of(sharedTrustManager),
            sharedClientKeyPair.getPrivate(),
            expiredClientCert);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(expiredClientCert);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isFalse();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testFailure_expiredTrustedClientCertWhenValidationEnabled_doesNotSetChainAttributes(
      SslProvider sslProvider) throws Exception {
    X509Certificate expiredClientCert =
        signKeyPair(
            sharedRootCa,
            sharedClientKeyPair,
            "epp.expired.example",
            Instant.parse("2000-01-01T00:00:00Z"),
            Instant.parse("2000-01-02T00:00:00Z"),
            "epp.expired.example");
    LocalAddress localAddress = new LocalAddress("EXPIRED_TRUSTED_VALIDATE_" + sslProvider);

    nettyExtension.setUpServer(
        localAddress,
        new SslServerInitializer<LocalChannel>(
            true,
            true,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(
                    sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
            Optional.of(sharedTrustManager)));
    nettyExtension.setUpClient(
        localAddress,
        getClientHandler(
            sslProvider,
            sharedServerSsc.cert(),
            sharedClientKeyPair.getPrivate(),
            expiredClientCert));

    Channel serverChannel = nettyExtension.getServerChannel();
    verifySslException(
        serverChannel,
        channel -> channel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get(),
        CertificateExpiredException.class);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isNull();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isNull();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_serverAuthOnlyClientCert_chainValidatedTrueAndExtractsHostnames(
      SslProvider sslProvider) throws Exception {
    X509Certificate serverAuthLeaf =
        signKeyPairWithEku(
            sharedRootCa,
            sharedClientKeyPair,
            "ignored.cn.example",
            KeyPurposeId.id_kp_serverAuth,
            "epp.serverauth.example");

    Channel serverChannel =
        connectMutualTls(
            "SERVER_AUTH_ONLY_EKU",
            sslProvider,
            true,
            Optional.of(sharedTrustManager),
            sharedClientKeyPair.getPrivate(),
            serverAuthLeaf);

    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
        .isEqualTo(serverAuthLeaf);
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isTrue();
    assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get())
        .containsExactly("epp.serverauth.example");
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinations")
  void testSuccess_clientAuthOnlyClientCert_handshakeSucceedsWithChainValidatedFalse(
      SslProvider sslProvider) throws Exception {
    X509Certificate clientAuthLeaf =
        signKeyPairWithEku(
            sharedRootCa,
            sharedClientKeyPair,
            "epp.clientauth.example",
            KeyPurposeId.id_kp_clientAuth,
            "epp.clientauth.example");

    List<String> sslInfoLogs = new CopyOnWriteArrayList<>();
    Handler logHandler = captureSslInfoLogs(sslInfoLogs, getCertificateHash(clientAuthLeaf));
    try {
      Channel serverChannel =
          connectMutualTls(
              "CLIENT_AUTH_ONLY_EKU",
              sslProvider,
              true,
              Optional.of(sharedTrustManager),
              sharedClientKeyPair.getPrivate(),
              clientAuthLeaf);

      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_PROMISE_KEY).get().get())
          .isEqualTo(clientAuthLeaf);
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY).get()).isFalse();
      assertThat(serverChannel.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get()).isEmpty();
      assertThat(sslInfoLogs).hasSize(1);
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Chain Validated: false");
      assertThat(sslInfoLogs.get(0)).contains("Extended key usage");
      assertThat(sslInfoLogs.get(0)).contains("Client Certificate Hostnames: []");
    } finally {
      Logger.getLogger(SslServerInitializer.class.getName()).removeHandler(logHandler);
    }
  }

  @Test
  void testFailure_validateClientCertWithoutRequireClientCert_throws() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SslServerInitializer<LocalChannel>(
                false,
                true,
                SslProvider.JDK,
                Suppliers.ofInstance(
                    new TlsCredentials(
                        sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert())))));
  }

  @Test
  void testFailure_missingTrustManagerWhenClientCertRequired_throws() {
    assertThrows(
        NullPointerException.class,
        () ->
            new SslServerInitializer<LocalChannel>(
                true,
                false,
                SslProvider.JDK,
                Suppliers.ofInstance(
                    new TlsCredentials(
                        sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SslServerInitializer<LocalChannel>(
                true,
                false,
                SslProvider.JDK,
                Suppliers.ofInstance(
                    new TlsCredentials(
                        sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
                Optional.empty()));
  }

  @SuppressWarnings("unused")
  static Stream<Arguments> provideTestCombinationsWithProtocols() {
    Stream.Builder<Arguments> args = Stream.builder();
    for (String protocol : ImmutableList.of("TLSv1.2", "TLSv1.3")) {
      args.add(Arguments.of(SslProvider.JDK, protocol));
      if (OpenSsl.isAvailable()) {
        args.add(Arguments.of(SslProvider.OPENSSL, protocol));
      }
    }
    return args.build();
  }

  @ParameterizedTest
  @MethodSource("provideTestCombinationsWithProtocols")
  void testSuccess_cachedSslContext_twoConnectionsThreeTierChainPreservesIntermediates(
      SslProvider sslProvider, String protocol) throws Exception {
    X509Certificate threeTierLeaf =
        signKeyPair(
            sharedIntermediateKeyPair.getPrivate(),
            sharedIntermediateCa,
            sharedClientKeyPair,
            "ignored.cn.example",
            LONG_VALID_FROM,
            LONG_VALID_TO,
            "epp.resumption.example");

    SslServerInitializer<LocalChannel> sharedServerInitializer =
        new SslServerInitializer<>(
            true,
            true,
            sslProvider,
            Suppliers.ofInstance(
                new TlsCredentials(
                    sharedServerSsc.key(), ImmutableList.of(sharedServerSsc.cert()))),
            Optional.of(sharedTrustManager));

    AtomicInteger serverCertVerifications = new AtomicInteger();
    X509TrustManager baseServerTrustManager = createTrustManager(sharedServerSsc.cert());
    X509TrustManager countingServerTrustManager =
        new X509TrustManager() {
          @Override
          public void checkClientTrusted(X509Certificate[] chain, String authType)
              throws CertificateException {
            baseServerTrustManager.checkClientTrusted(chain, authType);
          }

          @Override
          public void checkServerTrusted(X509Certificate[] chain, String authType)
              throws CertificateException {
            serverCertVerifications.incrementAndGet();
            baseServerTrustManager.checkServerTrusted(chain, authType);
          }

          @Override
          public X509Certificate[] getAcceptedIssuers() {
            return baseServerTrustManager.getAcceptedIssuers();
          }
        };

    // Share one JDK client SslContext across both connections so the client actively attempts both
    // RFC 5077 TLS 1.2 session tickets and TLS 1.3 PSKs against both JDK and OPENSSL servers.
    SslContext sharedClientSslContext =
        SslContextBuilder.forClient()
            .trustManager(countingServerTrustManager)
            .keyManager(sharedClientKeyPair.getPrivate(), threeTierLeaf, sharedIntermediateCa)
            .sslProvider(SslProvider.JDK)
            .protocols(protocol)
            .build();

    record ObservedConnection(
        boolean chainValidated,
        ImmutableList<String> hostnames,
        int peerCertCount,
        String sessionIdHex) {}

    List<CompletableFuture<ObservedConnection>> observedConnections =
        ImmutableList.of(new CompletableFuture<>(), new CompletableFuture<>());
    AtomicInteger connectionIndex = new AtomicInteger();
    LocalAddress localAddress =
        new LocalAddress("SESSION_RESUMPTION_3TIER_" + sslProvider + "_" + protocol);
    EventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(2);
    Channel serverChannel = null;
    try {
      serverChannel =
          new ServerBootstrap()
              .group(eventLoopGroup)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      int idx = connectionIndex.getAndIncrement();
                      ch.pipeline()
                          .addLast(sharedServerInitializer)
                          .addLast(
                              new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx)
                                    throws Exception {
                                  SslHandler sslHandler = ch.pipeline().get(SslHandler.class);
                                  ch.attr(CLIENT_CERTIFICATE_PROMISE_KEY)
                                      .get()
                                      .addListener(
                                          future -> {
                                            if (future.isSuccess()) {
                                              try {
                                                SSLSession session =
                                                    sslHandler.engine().getSession();
                                                boolean validated =
                                                    ch.attr(CLIENT_CERTIFICATE_CHAIN_VALIDATED_KEY)
                                                        .get();
                                                ImmutableList<String> hosts =
                                                    ch.attr(CLIENT_CERTIFICATE_HOSTNAMES_KEY).get();
                                                String sessionId =
                                                    HexFormat.of().formatHex(session.getId());
                                                observedConnections
                                                    .get(idx)
                                                    .complete(
                                                        new ObservedConnection(
                                                            validated,
                                                            hosts,
                                                            session.getPeerCertificates().length,
                                                            sessionId));
                                              } catch (SSLPeerUnverifiedException
                                                  | RuntimeException e) {
                                                observedConnections
                                                    .get(idx)
                                                    .completeExceptionally(e);
                                              }
                                            } else {
                                              observedConnections
                                                  .get(idx)
                                                  .completeExceptionally(future.cause());
                                            }
                                          });
                                  super.channelActive(ctx);
                                }

                                @Override
                                @SuppressWarnings("FutureReturnValueIgnored")
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                  // Echo application data so TLS 1.3 NewSessionTicket records
                                  // sent after Finished are flushed and processed by the client
                                  // before connection #1 closes.
                                  ctx.writeAndFlush(msg);
                                }
                              });
                    }
                  })
              .bind(localAddress)
              .syncUninterruptibly()
              .channel();

      for (int i = 0; i < 2; i++) {
        CountDownLatch echoReceived = new CountDownLatch(1);
        Channel clientChannel =
            new Bootstrap()
                .group(eventLoopGroup)
                .channel(LocalChannel.class)
                .handler(
                    new ChannelInitializer<LocalChannel>() {
                      @Override
                      protected void initChannel(LocalChannel ch) {
                        SslHandler sslHandler =
                            sharedClientSslContext.newHandler(ch.alloc(), SSL_HOST, SSL_PORT);
                        SSLEngine sslEngine = sslHandler.engine();
                        SSLParameters sslParameters = sslEngine.getSSLParameters();
                        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
                        sslEngine.setSSLParameters(sslParameters);
                        ch.pipeline()
                            .addLast(sslHandler)
                            .addLast(
                                new ChannelInboundHandlerAdapter() {
                                  @Override
                                  public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ByteBuf buf = (ByteBuf) msg;
                                    try {
                                      if ("ping".equals(buf.toString(UTF_8))) {
                                        echoReceived.countDown();
                                      }
                                    } finally {
                                      buf.release();
                                    }
                                  }
                                });
                      }
                    })
                .connect(localAddress)
                .syncUninterruptibly()
                .channel();
        try {
          clientChannel
              .pipeline()
              .get(SslHandler.class)
              .handshakeFuture()
              .get(10, TimeUnit.SECONDS);
          clientChannel
              .writeAndFlush(Unpooled.wrappedBuffer("ping".getBytes(UTF_8)))
              .syncUninterruptibly();
          assertThat(echoReceived.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
          clientChannel.close().syncUninterruptibly();
        }
      }

      ObservedConnection first = observedConnections.get(0).get(10, TimeUnit.SECONDS);
      ObservedConnection second = observedConnections.get(1).get(10, TimeUnit.SECONDS);
      assertThat(first.chainValidated()).isTrue();
      assertThat(first.hostnames()).containsExactly("epp.resumption.example");
      assertThat(first.peerCertCount()).isEqualTo(2);
      assertThat(second.chainValidated()).isTrue();
      assertThat(second.hostnames()).containsExactly("epp.resumption.example");
      assertThat(second.peerCertCount()).isEqualTo(2);
      if (!first.sessionIdHex().isEmpty() && !second.sessionIdHex().isEmpty()) {
        assertThat(second.sessionIdHex()).isNotEqualTo(first.sessionIdHex());
      }
      // Every connection must perform a full handshake (verifying the server cert twice) rather
      // than resuming via session ID or stateless NewSessionTicket.
      assertThat(serverCertVerifications.get()).isEqualTo(2);
    } finally {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      eventLoopGroup.shutdownGracefully().syncUninterruptibly();
    }
  }

  @Test
  void testFormatHostnamesForLog_boundsOutput() {
    assertThrows(NullPointerException.class, () -> formatHostnamesForLog(null));
    assertThat(formatHostnamesForLog(ImmutableList.of())).isEqualTo("[]");
    ImmutableList<String> tenHosts =
        IntStream.range(0, 10).mapToObj(i -> "h" + i + ".example.tld").collect(toImmutableList());
    assertThat(formatHostnamesForLog(tenHosts)).isEqualTo(tenHosts.toString());

    ImmutableList<String> elevenHosts =
        IntStream.range(0, 11).mapToObj(i -> "h" + i + ".example.tld").collect(toImmutableList());
    assertThat(formatHostnamesForLog(elevenHosts))
        .isEqualTo(
            "[h0.example.tld, h1.example.tld, h2.example.tld, h3.example.tld, h4.example.tld,"
                + " h5.example.tld, h6.example.tld, h7.example.tld, h8.example.tld,"
                + " h9.example.tld, ... (11 total)]");
  }

  @Test
  void testFormatFailureReasonForLog_sanitizesAndBoundsOutput() {
    assertThrows(NullPointerException.class, () -> formatFailureReasonForLog(null));
    assertThat(formatFailureReasonForLog(Optional.empty())).isEqualTo("none");
    assertThat(formatFailureReasonForLog(Optional.of("CertPathValidatorException: untrusted")))
        .isEqualTo("CertPathValidatorException: untrusted");
    assertThat(formatFailureReasonForLog(Optional.of("line1\r\nline2\nline3\rline4")))
        .isEqualTo("line1  line2 line3 line4");

    String exactLimit = "a".repeat(512);
    assertThat(formatFailureReasonForLog(Optional.of(exactLimit))).isEqualTo(exactLimit);

    String overLimit = "a".repeat(600);
    String formatted = formatFailureReasonForLog(Optional.of(overLimit));
    assertThat(formatted).hasLength(512);
    assertThat(formatted).isEqualTo("a".repeat(509) + "...");
  }

  /** Returns true if v1 is larger or equals to v2. */
  private static boolean compareSemanticVersion(
      ImmutableList<Integer> v1, ImmutableList<Integer> v2) {
    for (int i : ImmutableList.of(0, 1, 2)) {
      if (v1.get(i) > v2.get(i)) {
        return true;
      }
      if (v1.get(i) < v2.get(i)) {
        return false;
      }
    }
    return true;
  }
}
