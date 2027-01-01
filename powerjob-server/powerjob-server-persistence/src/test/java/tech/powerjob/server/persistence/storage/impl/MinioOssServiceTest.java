package tech.powerjob.server.persistence.storage.impl;

import org.apache.commons.lang3.StringUtils;
import tech.powerjob.server.common.utils.TestUtils;
import tech.powerjob.server.extension.dfs.DFsService;

import java.util.Map;
import java.util.Optional;

/**
 * MinioOssServiceTest
 * 测试需要先部署 minio，并在 ~/.powerjob_test 中配置 minioEndpoint、minioAccessKey、minioSecretKey，没有配置则跳过
 *
 * @author tjq
 * @since 2024/2/26
 */
class MinioOssServiceTest extends AbstractDfsServiceTest {

    private static final String BUCKET = "pj2";

    @Override
    protected Optional<DFsService> fetchService() {
        Map<String, Object> config = TestUtils.fetchTestConfig();
        String endpoint = (String) config.get("minioEndpoint");
        String accessKey = (String) config.get("minioAccessKey");
        String secretKey = (String) config.get("minioSecretKey");
        if (StringUtils.isAnyEmpty(endpoint, accessKey, secretKey)) {
            return Optional.empty();
        }

        MinioOssService minioOssService = new MinioOssService();
        minioOssService.initOssClient(endpoint, BUCKET, accessKey, secretKey);
        return Optional.of(minioOssService);
    }
}
