/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settings.network.remotesupport;

import android.content.Context;

import com.android.settings.core.BasePreferenceController;

import java.io.File;

/**
 * Shows the Remote support entry only when the product ships tailscaled
 * (hardware/radicales/remotesupport/remotesupport.mk).
 */
public class RemoteSupportPreferenceController extends BasePreferenceController {

    static final String TAILSCALED = "/system_ext/bin/tailscaled";

    public RemoteSupportPreferenceController(Context context, String preferenceKey) {
        super(context, preferenceKey);
    }

    @Override
    public int getAvailabilityStatus() {
        return new File(TAILSCALED).exists() ? AVAILABLE : UNSUPPORTED_ON_DEVICE;
    }
}
