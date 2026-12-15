package com.sven.cardesk.adb

import android.content.Context
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import com.sven.cardesk.core.log.AppLog
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import java.util.Random

/**
 * ADB 密钥 / 证书统一存储。
 *
 * <p>无线调试配对（TLS）与本地 5555 端口（传统 RSA 认证）必须使用同一对 RSA 密钥：
 * 配对阶段 adbd 记录的就是这张证书对应的公钥，之后通过 `tcpip:5555` 切到 5555
 * 端口时无需再弹出“允许 USB 调试”授权框。</p>
 *
 * <p>密钥沿用旧版 LocalAdbClient 的文件（adb_private_key / adb_public_key），
 * 保证已经授权过 5555 端口的设备升级后仍然有效；证书在首次需要 TLS 时生成。</p>
 */
internal object AdbIdentityStore {

    private const val TAG = "AdbIdentityStore"
    private const val ALGORITHM = "SHA512withRSA"
    private const val DEVICE_NAME = "车小伴"
    private const val CERT_VALID_YEARS = 10

    private val lock = Any()

    @Volatile
    private var cached: Identity? = null

    class Identity(
        val crypto: AdbCrypto,
        val privateKey: PrivateKey,
        val certificate: X509Certificate
    )

    fun get(context: Context): Identity {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            return loadOrCreate(context.applicationContext).also { cached = it }
        }
    }

    fun getCrypto(context: Context): AdbCrypto = get(context).crypto

    fun deviceName(): String = DEVICE_NAME

    private fun loadOrCreate(context: Context): Identity {
        val dir = context.filesDir
        dir.mkdirs()
        val privateFile = File(dir, "adb_private_key")
        val publicFile = File(dir, "adb_public_key")
        val certFile = File(dir, "adb_cert.pem")
        val base64 = MyAdbBase64()

        try {
            if (!privateFile.exists() || !publicFile.exists()) {
                AppLog.logI("$TAG 未发现 ADB 密钥，生成新密钥")
                val generated = AdbCrypto.generateAdbKeyPair(base64)
                generated.saveAdbKeyPair(privateFile, publicFile)
            }
            val crypto = AdbCrypto.loadAdbKeyPair(base64, privateFile, publicFile)
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(
                PKCS8EncodedKeySpec(privateFile.readBytes())
            )
            val publicKey = keyFactory.generatePublic(
                X509EncodedKeySpec(publicFile.readBytes())
            )
            var certificate = readCertificate(certFile)
            val certificateMatchesName = certificate?.let { cert ->
                runCatching {
                    cert.subjectX500Principal.name.contains(DEVICE_NAME)
                }.getOrDefault(false)
            } ?: false
            if (certificate == null ||
                !certificateMatchesName ||
                !certificate.publicKey.encoded.contentEquals(publicKey.encoded)
            ) {
                AppLog.logI("$TAG 生成 ADB TLS 证书（CN=$DEVICE_NAME）")
                certificate = generateCertificate(privateKey, publicKey)
                writeCertificate(certFile, certificate)
            }
            return Identity(crypto, privateKey, certificate)
        } catch (firstError: Throwable) {
            AppLog.logW("$TAG 读取 ADB 密钥失败，重新生成：${firstError.message}")
            runCatching {
                privateFile.delete()
                publicFile.delete()
                certFile.delete()
            }
            val generated = AdbCrypto.generateAdbKeyPair(base64)
            generated.saveAdbKeyPair(privateFile, publicFile)
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(
                PKCS8EncodedKeySpec(privateFile.readBytes())
            )
            val publicKey = keyFactory.generatePublic(
                X509EncodedKeySpec(publicFile.readBytes())
            )
            val certificate = generateCertificate(privateKey, publicKey)
            writeCertificate(certFile, certificate)
            return Identity(generated, privateKey, certificate)
        }
    }

    private fun readCertificate(file: File): X509Certificate? {
        if (!file.exists()) return null
        return runCatching {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(file.readBytes())) as X509Certificate
        }.onFailure {
            AppLog.logW("$TAG 读取 ADB 证书失败：${it.message}")
        }.getOrNull()
    }

    private fun generateCertificate(
        privateKey: PrivateKey,
        publicKey: PublicKey
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60L * 60L * 1000L)
        val notAfter = Date(now + CERT_VALID_YEARS * 365L * 24L * 60L * 60L * 1000L)
        val subject = X500Name("CN=$DEVICE_NAME")

        val extensions = CertificateExtensions().apply {
            set(
                "SubjectKeyIdentifier",
                SubjectKeyIdentifierExtension(KeyIdentifier(publicKey).identifier)
            )
            set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
        }
        val serial = (Random().nextInt(Int.MAX_VALUE - 1) + 1)
        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(serial))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(ALGORITHM)))
            set("subject", CertificateSubjectName(subject))
            set("key", CertificateX509Key(publicKey))
            set("validity", CertificateValidity(notBefore, notAfter))
            set("issuer", CertificateIssuerName(subject))
            set("extensions", extensions)
        }
        val impl = X509CertImpl(info)
        impl.sign(privateKey, ALGORITHM)
        return impl
    }

    private fun writeCertificate(file: File, certificate: X509Certificate) {
        val encoded = android.util.Base64.encodeToString(
            certificate.encoded,
            android.util.Base64.NO_WRAP
        )
        val body = encoded.chunked(64).joinToString("\n")
        val pem = buildString {
            append("-----BEGIN CERTIFICATE-----\n")
            append(body)
            append("\n-----END CERTIFICATE-----\n")
        }
        file.writeText(pem)
    }
}
