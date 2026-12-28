package tech.powerjob.server.core.service;

import java.util.List;

import tech.powerjob.common.PowerQuery;
import tech.powerjob.common.request.http.RunJobRequest;
import tech.powerjob.common.request.http.SaveJobInfoRequest;
import tech.powerjob.common.response.JobInfoDTO;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;

/**
 * JobService
 *
 * @author tjq
 * @since 2023/3/4
 */
public interface JobService {

    Long saveJob(SaveJobInfoRequest request);

    JobInfoDO copyJob(Long jobId);

    JobInfoDTO fetchJob(Long jobId);

    List<JobInfoDTO> fetchAllJob(Long appId);
    /**
     * @描述		查询appId下所有的任务信息
     * @author	ZhangYi
     * @时间		2026年8月25日 11:31:36
     * @param 	appIds
     * @param 	status
     * @return
     */
    List<JobInfoDTO> fetchAllJob(List<Long> appIds, List<Integer> status);
    /**
     * @描述		c查询appId下所有的任务实例信息
     * @author	ZhangYi
     * @时间		2026年8月25日 11:32:53
     * @param appIds
     * @param status
     * @return
     */
    List<InstanceInfoDO> fetchAllInstance(List<Long> appIds, List<Integer> status);
    /**
	 * @描述		删除任务实例
	 * @author	ZhangYi
	 * @时间		2026年8月25日 11:34:12
	 * @param instanceId
	 */
    void deleteInstance(Long instanceId);
    /***
     * @author wzt
     * @version 1.0.0
     * @description: queryJobByIdList
     * @params [jobIdList]
     * @return java.util.List<tech.powerjob.common.response.JobInfoDTO>
     * @time 2025/7/21 11:49
     */
    List<JobInfoDTO> queryJobByIdList(List<Long> jobIdList);

    List<JobInfoDTO> queryJob(PowerQuery powerQuery);

    long runJob(Long appId, RunJobRequest runJobRequest);

    void deleteJob(Long jobId);

    void disableJob(Long jobId);

    void enableJob(Long jobId);

    SaveJobInfoRequest exportJob(Long jobId);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: queryJobByNameList
     * @params [nameList]
     * @return java.util.List<tech.powerjob.common.response.JobInfoDTO>
     * @time 2025/11/20 11:47
     */
    List<JobInfoDTO> queryJobByNameList(List<String> nameList);
}
