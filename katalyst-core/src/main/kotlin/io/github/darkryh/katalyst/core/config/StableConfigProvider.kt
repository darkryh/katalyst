package io.github.darkryh.katalyst.core.config

import io.github.darkryh.katalyst.core.annotation.KatalystInternalApi

/**
 * A snapshot provider whose keys and raw values stay stable throughout binding.
 *
 * A raw [ConfigProvider.get] with a null default returns null exactly when the key is absent.
 */
@KatalystInternalApi
interface StableConfigProvider : ConfigProvider
