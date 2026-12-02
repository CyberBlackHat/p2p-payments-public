package com.example.playground.identity;

import com.example.playground.api.ApiException;

import java.util.regex.Pattern;

public final class PhoneNumbers {
    private static final Pattern E164 = Pattern.compile("\\+[1-9][0-9]{1,14}");

    private PhoneNumbers() {
    }

    public static String canonical(String phone) {
        if (phone == null || !E164.matcher(phone).matches()) {
            throw new ApiException(400, "INVALID_PHONE", "Provide a phone number in E.164 format.");
        }
        return phone;
    }
}
