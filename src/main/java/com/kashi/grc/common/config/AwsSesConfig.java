package com.kashi.grc.common.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sesv2.SesV2Client;

/**
 * The SES client.
 *
 * SES has its OWN settings, each falling back to the S3 ones so nothing
 * changes until you set them:
 *   aws.ses.region      the region where kashiguard.com is verified in SES
 *                       (falls back to aws.region, then aws.s3.region). SES
 *                       identities, sandbox status and quotas are PER REGION —
 *                       a domain verified in ap-south-1 cannot send from us-east-1.
 *   aws.ses.access-key / aws.ses.secret-key
 *                       an IAM user allowed ses:SendEmail and ses:SendRawEmail
 *                       (falls back to the S3 user, which often lacks them —
 *                       every send then fails with AccessDenied).
 */
@Configuration
public class AwsSesConfig {

    @Value("${aws.ses.region:${aws.region:${aws.s3.region}}}")
    private String awsRegion;

    @Value("${aws.ses.access-key:${aws.s3.access-key}}")
    private String accessKey;

    @Value("${aws.ses.secret-key:${aws.s3.secret-key}}")
    private String secretKey;

    @Bean
    public SesV2Client sesV2Client() {
        return SesV2Client.builder()
                .region(Region.of(awsRegion))
                .credentialsProvider(
                        StaticCredentialsProvider.create(
                                AwsBasicCredentials.create(accessKey, secretKey)
                        )
                )
                .build();
    }

    /** The region the SES client uses — shown by the email diagnostics. */
    public String sesRegion() { return awsRegion; }
}