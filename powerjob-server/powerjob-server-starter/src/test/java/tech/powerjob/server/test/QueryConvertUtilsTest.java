package tech.powerjob.server.test;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import tech.powerjob.common.request.query.PowerPageQuery;
import tech.powerjob.server.persistence.QueryConvertUtils;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;

import javax.annotation.Resource;
import javax.transaction.Transactional;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * test QueryConvertUtils
 *
 * @author tjq
 * @since 2021/1/16
 */
@Transactional
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class QueryConvertUtilsTest {

    /**
     * 所有用例共用一个数据库，使用单独的应用 ID，避免查到其他用例的数据
     */
    private static final long APP_ID = 20210116L;
    private static final long OTHER_APP_ID = 20210117L;

    private static final String DAILY = "daily-report";
    private static final String WEEKLY = "weekly-report";
    private static final String CLEANUP = "cleanup";
    private static final String OTHER_APP_JOB = "other-app-report";

    @Resource
    private JobInfoRepository jobInfoRepository;

    private final TestQuery query = new TestQuery();

    @BeforeEach
    public void prepareJobs() {
        // 写入顺序与按 status 升序、降序都不同
        saveJob(APP_ID, WEEKLY, 2, "tag");
        saveJob(APP_ID, DAILY, 1, null);
        saveJob(APP_ID, CLEANUP, 3, "tag");
        saveJob(OTHER_APP_ID, OTHER_APP_JOB, 2, "tag");
        query.setAppIdEq(APP_ID);
    }

    @Test
    public void testEq() {
        query.setStatusEq(2);
        assertFound(WEEKLY);
    }

    @Test
    public void testNotEq() {
        query.setStatusNotEq(2);
        assertFound(DAILY, CLEANUP);
    }

    @Test
    public void testLike() {
        query.setJobNameLike("ly-rep");
        assertFound(DAILY, WEEKLY);
    }

    @Test
    public void testNotLike() {
        query.setJobNameNotLike("ly-rep");
        assertFound(CLEANUP);
    }

    @Test
    public void testLt() {
        query.setStatusLt(2);
        assertFound(DAILY);
    }

    @Test
    public void testLtEq() {
        query.setStatusLtEq(2);
        assertFound(DAILY, WEEKLY);
    }

    @Test
    public void testGt() {
        query.setStatusGt(2);
        assertFound(CLEANUP);
    }

    @Test
    public void testGtEq() {
        query.setStatusGtEq(2);
        assertFound(WEEKLY, CLEANUP);
    }

    @Test
    public void testIn() {
        query.setStatusIn(Lists.newArrayList(1, 3));
        assertFound(DAILY, CLEANUP);
    }

    @Test
    public void testNotIn() {
        query.setStatusNotIn(Lists.newArrayList(1, 3));
        assertFound(WEEKLY);
    }

    @Test
    public void testIsNull() {
        query.setTagIsNull(true);
        assertFound(DAILY);
    }

    @Test
    public void testIsNotNull() {
        query.setTagIsNotNull(true);
        assertFound(WEEKLY, CLEANUP);
    }

    @Test
    public void testAppIdEq() {
        assertFound(DAILY, WEEKLY, CLEANUP);

        query.setAppIdEq(OTHER_APP_ID);
        assertFound(OTHER_APP_JOB);
    }

    @Test
    public void testSort() {
        query.setSortBy("status");

        query.setAsc(true);
        assertEquals(Lists.newArrayList(DAILY, WEEKLY, CLEANUP), findJobNames());

        query.setAsc(false);
        assertEquals(Lists.newArrayList(CLEANUP, WEEKLY, DAILY), findJobNames());
    }

    private void assertFound(String... jobNames) {
        List<String> found = findJobNames();
        assertEquals(jobNames.length, found.size());
        assertEquals(Sets.newHashSet(jobNames), Sets.newHashSet(found));
    }

    private List<String> findJobNames() {
        return jobInfoRepository.findAll(QueryConvertUtils.toSpecification(query), QueryConvertUtils.toPageable(query))
                .getContent().stream().map(JobInfoDO::getJobName).collect(Collectors.toList());
    }

    private void saveJob(long appId, String jobName, int status, String tag) {
        JobInfoDO job = new JobInfoDO();
        job.setAppId(appId);
        job.setJobName(jobName);
        job.setStatus(status);
        job.setTag(tag);
        jobInfoRepository.save(job);
    }

    @Getter
    @Setter
    public static class TestQuery extends PowerPageQuery {
        private Integer statusEq;
        private Integer statusNotEq;
        private String jobNameLike;
        private String jobNameNotLike;
        private Integer statusLt;
        private Integer statusLtEq;
        private Integer statusGt;
        private Integer statusGtEq;
        private List<Integer> statusIn;
        private List<Integer> statusNotIn;
        private Boolean tagIsNull;
        private Boolean tagIsNotNull;
    }
}
