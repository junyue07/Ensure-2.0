package com.ensure.engine.masking;

import com.ensure.contracts.SensitivityLevel;
import com.ensure.contracts.SensitiveType;
import static com.ensure.contracts.SensitivityLevel.*;

/** 实验分级。项目公开状态只由可信业务方提供，公开不等于授予明文权限。 */
public final class SensitivityClassifier {
    public SensitivityLevel classify(SensitiveType type, AccessContext access) {
        return switch (type) {
            case ID_CARD -> RESTRICTED;
            case STUDENT_ID, PHONE, EMAIL -> CONFIDENTIAL;
            case PERSON, ORGANIZATION -> INTERNAL;
            case PROJECT -> access.trusted() && access.published() ? PUBLIC : CONFIDENTIAL;
            case UNKNOWN -> UNKNOWN;
        };
    }
}
