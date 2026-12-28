package tech.powerjob.client;

import java.util.List;

import tech.powerjob.common.model.JobIdListInfo;
import tech.powerjob.common.model.RetryInstanceListInfo;
import tech.powerjob.common.model.RunJobIdListInfo;
import tech.powerjob.common.model.SaveJobListInfo;
import tech.powerjob.common.request.http.RunJobRequest;
import tech.powerjob.common.request.http.SaveJobInfoRequest;
import tech.powerjob.common.request.http.SaveWorkflowNodeRequest;
import tech.powerjob.common.request.http.SaveWorkflowRequest;
import tech.powerjob.common.request.query.InstancePageQuery;
import tech.powerjob.common.request.query.JobInfoQuery;
import tech.powerjob.common.response.InstanceInfoDTO;
import tech.powerjob.common.response.JobInfoDTO;
import tech.powerjob.common.response.PageResult;
import tech.powerjob.common.response.PowerResultDTO;
import tech.powerjob.common.response.ResultDTO;
import tech.powerjob.common.response.WorkflowInfoDTO;
import tech.powerjob.common.response.WorkflowInstanceInfoDTO;
import tech.powerjob.common.response.WorkflowNodeInfoDTO;

/**
 * PowerJobClient, the client for OpenAPI.
 *
 * @author tjq
 * @since 2023/3/5
 */
public interface IPowerJobClient {

    /* ************* Job 区 ************* */

    ResultDTO<SaveJobInfoRequest> exportJob(Long jobId);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: 批量导出job
     * @params [jobIdInfo]
     * @return tech.powerjob.common.response.ResultDTO<java.util.List<tech.powerjob.common.request.http.SaveJobInfoRequest>>
     * @time 2025/7/24 17:58
     */
    ResultDTO<List<SaveJobInfoRequest>> exportJobList(JobIdListInfo jobIdInfo);

    ResultDTO<Long> saveJob(SaveJobInfoRequest request);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: 批量保存job
     * @params [saveJobListInfo]
     * @return tech.powerjob.common.response.ResultDTO<java.util.List<java.lang.Long>>
     * @time 2025/7/24 18:19
     */
    ResultDTO<List<SaveJobInfoRequest>> saveJobList(SaveJobListInfo saveJobListInfo);

    ResultDTO<Long> copyJob(Long jobId);

    ResultDTO<JobInfoDTO> fetchJob(Long jobId);

    ResultDTO<List<JobInfoDTO>> fetchAllJob();

    /***
     * @author wzt
     * @version 1.0.0
     * @description: queryJobByIdList
     * @params [jobIdList]
     * @return tech.powerjob.common.response.ResultDTO<java.util.List<tech.powerjob.common.response.JobInfoDTO>>
     * @time 2025/7/21 11:48
     */
    ResultDTO<List<JobInfoDTO>> queryJobByIdList(List<Long> jobIdList);

    ResultDTO<List<JobInfoDTO>> queryJobByNameList(List<String> jobNameList);

    ResultDTO<List<JobInfoDTO>> queryJob(JobInfoQuery powerQuery);

    ResultDTO<Void> disableJob(Long jobId);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: disableJobList
     * @params [jobIdList]
     * @return tech.powerjob.common.response.ResultDTO<java.lang.Void>
     * @time 2025/7/21 14:03
     */
    ResultDTO<Void> disableJobList(JobIdListInfo jobIdInfo);

    ResultDTO<Void> enableJob(Long jobId);

    ResultDTO<Void> deleteJob(Long jobId);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: deleteJobList
     * @params [jobIdInfo]
     * @return tech.powerjob.common.response.ResultDTO<java.lang.Void>
     * @time 2025/7/21 13:38
     */
    ResultDTO<Void> deleteJobList(JobIdListInfo jobIdInfo);

    ResultDTO<Long> runJob(Long jobId, String instanceParams, long delayMS);

    /***
     * @author wzt
     * @version 1.0.0
     * @description: runJobList
     * @params [jobId, instanceParams, delayMS]
     * @return tech.powerjob.common.response.ResultDTO<java.util.List<java.lang.Long>>
     * @time 2025/7/21 14:15
     */
    ResultDTO<List<Long>> runJobList(List<RunJobIdListInfo> runJobIdListInfoList);

    PowerResultDTO<Long> runJob(RunJobRequest runJobRequest);

    /* ************* Instance API list ************* */

    ResultDTO<Void> stopInstance(Long instanceId);

    ResultDTO<Void> cancelInstance(Long instanceId);

    ResultDTO<Void> retryInstance(Long instanceId);

    ResultDTO<Void> retryInstanceList(RetryInstanceListInfo retryInstanceListInfo);

    ResultDTO<Integer> fetchInstanceStatus(Long instanceId);

    ResultDTO<InstanceInfoDTO> fetchInstanceInfo(Long instanceId);

    ResultDTO<PageResult<InstanceInfoDTO>> queryInstanceInfo(InstancePageQuery instancePageQuery);

    ResultDTO<List<InstanceInfoDTO>> queryInstanceByJobIdList(List<Long> jobIdList);

    /* ************* Workflow API list ************* */
    ResultDTO<Long> saveWorkflow(SaveWorkflowRequest request);

    ResultDTO<Long> copyWorkflow(Long workflowId);

    ResultDTO<List<WorkflowNodeInfoDTO>> saveWorkflowNode(List<SaveWorkflowNodeRequest> requestList);

    ResultDTO<WorkflowInfoDTO> fetchWorkflow(Long workflowId);

    ResultDTO<Void> disableWorkflow(Long workflowId);

    ResultDTO<Void> enableWorkflow(Long workflowId);

    ResultDTO<Void> deleteWorkflow(Long workflowId);

    ResultDTO<Long> runWorkflow(Long workflowId, String initParams, long delayMS);

    /* ************* Workflow Instance API list ************* */

    ResultDTO<Void> stopWorkflowInstance(Long wfInstanceId);

    ResultDTO<Void> retryWorkflowInstance(Long wfInstanceId);

    ResultDTO<Void> markWorkflowNodeAsSuccess(Long wfInstanceId, Long nodeId);

    ResultDTO<WorkflowInstanceInfoDTO> fetchWorkflowInstanceInfo(Long wfInstanceId);
}
