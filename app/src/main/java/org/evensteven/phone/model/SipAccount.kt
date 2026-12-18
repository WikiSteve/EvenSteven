package org.evensteven.phone.model

import androidx.annotation.StringRes
import org.evensteven.phone.R

val SipMediaEncryption.labelRes: Int
    get() = when (this) {
        SipMediaEncryption.NONE -> R.string.enc_none
        SipMediaEncryption.SRTP -> R.string.enc_srtp
        SipMediaEncryption.DTLS -> R.string.enc_dtls
        SipMediaEncryption.ZRTP -> R.string.enc_zrtp
    }

/** App-side localized name for the core-model [ProviderPreset] enum (#11 slice 2). */
val ProviderPreset.nameRes: Int?
    @StringRes get() = when (this) {
        ProviderPreset.LOCAL_PBX -> R.string.provider_local_name
        ProviderPreset.CUSTOM -> R.string.provider_custom_name
        else -> null
    }

/** App-side label for the core-model [RegistrationState] enum (#14 extraction). */
val RegistrationState.labelRes: Int
    @StringRes get() = when (this) {
        RegistrationState.UNREGISTERED -> R.string.reg_unregistered
        RegistrationState.REGISTERING -> R.string.reg_registering
        RegistrationState.REGISTERED -> R.string.reg_registered
        RegistrationState.ERROR -> R.string.reg_error
    }

