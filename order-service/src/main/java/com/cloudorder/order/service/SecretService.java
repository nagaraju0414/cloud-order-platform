package com.cloudorder.order.service;

import com.google.cloud.secretmanager.v1.AccessSecretVersionRequest;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import com.google.cloud.secretmanager.v1.SecretVersionName;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;

@Service
public class SecretService {
    private static final String SECRET_ID = "order-service-secret";

    private final String projectId;

    public SecretService(
            @Value("${gcp.project-id:cloud-order-platform-517608}") String projectId) {
        this.projectId = projectId;
    }

    String secretVersionName() {
        return SecretVersionName.of(projectId, SECRET_ID, "latest").toString();
    }

    public boolean secretExists() throws IOException {
        try (SecretManagerServiceClient client =
                     SecretManagerServiceClient.create()) {

            client.accessSecretVersion(
                    AccessSecretVersionRequest.newBuilder()
                            .setName(secretVersionName())
                            .build());

            return true;
        }
    }
}
