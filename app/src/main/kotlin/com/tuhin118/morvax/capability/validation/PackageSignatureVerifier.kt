package com.tuhin118.morvax.capability.validation

import com.tuhin118.morvax.capability.model.CapabilityManifest

sealed interface SignatureVerificationResult {
    /**
     * Phase C verifies SHA-256 canonical integrity ONLY; cryptographic publisher
     * authenticity / digital signature verification is reserved for Phase D.
     */
    data object IntegrityOnlyPhaseC : SignatureVerificationResult
    data class VerifiedSignature(val signerFingerprintSha256: String) : SignatureVerificationResult
    data class Rejected(val reasonCode: String) : SignatureVerificationResult
}

/**
 * Extension point for Phase D External Plugin & Signed Package verification.
 */
interface PackageSignatureVerifier {
    fun verifyPackageOrigin(
        manifest: CapabilityManifest,
        canonicalSha256: String
    ): SignatureVerificationResult
}

class PhaseCIntegrityOnlySignatureHook : PackageSignatureVerifier {
    override fun verifyPackageOrigin(
        manifest: CapabilityManifest,
        canonicalSha256: String
    ): SignatureVerificationResult {
        return SignatureVerificationResult.IntegrityOnlyPhaseC
    }
}
