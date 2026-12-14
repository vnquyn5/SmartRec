package com.example.smartrec.service.impl;

import java.io.InputStream;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.service.FileChecksumService;
import com.example.smartrec.service.MinioService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class FileChecksumServiceImpl implements FileChecksumService {
    private final MinioService minioService;

    @Override
    public String calculateSha256(String objectKey) {
        try (InputStream inputStream = minioService.getObject(objectKey)) {
            return FileChecksumService.digest(inputStream).sha256();
        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "CHECKSUM_CALCULATION_FAILED",
                    "Không thể tính checksum SHA-256 cho file");
        }
    }

}
