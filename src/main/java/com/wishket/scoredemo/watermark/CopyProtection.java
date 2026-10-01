package com.wishket.scoredemo.watermark;

import java.io.IOException;
import java.util.UUID;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;

/** 사본의 Standard Protection 권한 정책 — 복사·추출·수정 차단, 인쇄 허용. */
public final class CopyProtection {

    private CopyProtection() { }

    /**
     * 복사·텍스트/이미지 추출·수정·조립·폼/주석 변경을 차단하고 인쇄는 허용한다.
     * 사용자 암호는 비워 누구나 열 수 있되, 소유자 암호는 무작위로 둔다 —
     * 사본은 불변 산출물이라 권한 해제가 필요하지 않다.
     * 표준 보호는 준수 리더에만 강제되는 방지선이다.
     */
    public static void apply(PDDocument doc) throws IOException {
        var perms = new AccessPermission();
        perms.setCanPrint(true);
        perms.setCanPrintFaithful(true);
        perms.setCanExtractContent(false);
        perms.setCanExtractForAccessibility(false);
        perms.setCanModify(false);
        perms.setCanModifyAnnotations(false);
        perms.setCanFillInForm(false);
        perms.setCanAssembleDocument(false);
        var policy = new StandardProtectionPolicy(
                UUID.randomUUID().toString(), "", perms);
        // 기본 40비트 RC4는 취약 — AES-256 명시
        policy.setEncryptionKeyLength(256);
        policy.setPreferAES(true);
        doc.protect(policy);
    }
}
