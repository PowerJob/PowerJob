package tech.powerjob.server.openapi;

import java.util.ArrayList;
import java.util.List;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tech.powerjob.client.module.AppAuthRequest;
import tech.powerjob.client.module.AppAuthResult;
import tech.powerjob.common.OpenAPIConstant;
import tech.powerjob.common.enums.ErrorCodes;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.exception.PowerJobException;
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
import tech.powerjob.common.response.WorkflowInstanceInfoDTO;
import tech.powerjob.server.core.instance.InstanceService;
import tech.powerjob.server.core.service.AppInfoService;
import tech.powerjob.server.core.service.CacheService;
import tech.powerjob.server.core.service.JobService;
import tech.powerjob.server.core.workflow.WorkflowInstanceService;
import tech.powerjob.server.core.workflow.WorkflowService;
import tech.powerjob.server.openapi.security.OpenApiSecurityService;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowNodeInfoDO;
import tech.powerjob.server.web.response.WorkflowInfoVO;

/**
 * 开放接口（OpenAPI）控制器，对接 oms-client
 *
 * @author tjq
 * @since 2020/4/15
 */
@Slf4j
@RestController
@RequestMapping(OpenAPIConstant.WEB_PATH)
@RequiredArgsConstructor
public class OpenAPIController {

    private final AppInfoService appInfoService;

    private final JobService jobService;

    private final InstanceService instanceService;

    private final WorkflowService workflowService;

    private final WorkflowInstanceService workflowInstanceService;

    private final OpenApiSecurityService openApiSecurityService;

    private final CacheService cacheService;


    @PostMapping(OpenAPIConstant.ASSERT)
    public ResultDTO<Long> assertAppName(String appName, @RequestParam(required = false) String password) {
        return ResultDTO.success(appInfoService.assertApp(appName, password, null));
    }

    /**
     * APP 鉴权
     * @param appAuthRequest 鉴权请求
     * @return 鉴权响应
     */
    @PostMapping(OpenAPIConstant.AUTH_APP)
    public PowerResultDTO<AppAuthResult> auth(@RequestBody AppAuthRequest appAuthRequest) {
        try {
            return PowerResultDTO.s(openApiSecurityService.authAppByParam(appAuthRequest));
        } catch (PowerJobException pje) {
            PowerResultDTO<AppAuthResult> f = PowerResultDTO.f(pje.getMessage());
            f.setCode(pje.getCode());
            return f;
        } catch (Throwable t) {

            log.error("[OpenAPIController] auth failed for request: {}", appAuthRequest, t);

            PowerResultDTO<AppAuthResult> f = PowerResultDTO.f(ExceptionUtils.getMessage(t));
            f.setCode(ErrorCodes.SYSTEM_UNKNOWN_ERROR.getCode());
            return f;
        }
    }

    /* ************* Job 区 ************* */

    @PostMapping(OpenAPIConstant.SAVE_JOB)
    public ResultDTO<Long> saveJob(@RequestBody SaveJobInfoRequest request) {
        if (request.getId() != null) {
            checkJobIdValid(request.getId(), request.getAppId());
        }
        return ResultDTO.success(jobService.saveJob(request));
    }

    @PostMapping(OpenAPIConstant.SAVE_JOB_LIST)
    public ResultDTO<List<SaveJobInfoRequest>> saveJobList(@RequestBody SaveJobListInfo saveJobListInfo) {
        List<SaveJobInfoRequest> requestList = new ArrayList<>();
        List<String> errorList = new ArrayList<>();
        int batchSize = 20;
        List<SaveJobInfoRequest> allRequests = saveJobListInfo.getRequestList();
        for (int i = 0; i < allRequests.size(); i += batchSize) {
            List<SaveJobInfoRequest> batch = allRequests.subList(i, Math.min(i + batchSize, allRequests.size()));
            batch.parallelStream().forEach(request -> {
                try {
                    Long jobId = jobService.saveJob(request);
                    Thread.sleep(1);
                    request.setId(jobId);
                    synchronized (requestList) {
                        requestList.add(request);
                    }
                } catch (Exception e) {
                    String errorMsg = "Job save failed for request: " + request + ", error: " + e.getMessage();
                    log.error(errorMsg, e);
                    synchronized (errorList) {
                        errorList.add(errorMsg);
                    }
                }
            });
        }
        if (!errorList.isEmpty()) {
            return ResultDTO.failed("部分任务保存失败: " + String.join("; ", errorList));
        }
        return ResultDTO.success(requestList);
    }

    @PostMapping(OpenAPIConstant.COPY_JOB)
    public ResultDTO<Long> copyJob(Long jobId) {
        return ResultDTO.success(jobService.copyJob(jobId).getId());
    }

    @PostMapping(OpenAPIConstant.EXPORT_JOB)
    public ResultDTO<SaveJobInfoRequest> exportJob(Long jobId, Long appId) {
        checkJobIdValid(jobId, appId);
        return ResultDTO.success(jobService.exportJob(jobId));
    }


    @PostMapping(OpenAPIConstant.EXPORT_JOB_LIST)
    public ResultDTO<List<SaveJobInfoRequest>> exportJobList(@RequestBody JobIdListInfo jobIdInfo) {
        List<SaveJobInfoRequest> saveJobInfoRequestList = new ArrayList<>();
        jobIdInfo.getJobIdList().forEach((jobId) -> {
            checkJobIdValid(jobId, jobIdInfo.getAppId());
            SaveJobInfoRequest saveJobInfoRequest = jobService.exportJob(jobId);
            saveJobInfoRequestList.add(saveJobInfoRequest);
        });

        return ResultDTO.success(saveJobInfoRequestList);
    }

    @PostMapping(OpenAPIConstant.FETCH_JOB)
    public ResultDTO<JobInfoDTO> fetchJob(Long jobId, Long appId) {
        checkJobIdValid(jobId, appId);
        return ResultDTO.success(jobService.fetchJob(jobId));
    }

    @PostMapping(OpenAPIConstant.FETCH_ALL_JOB)
    public ResultDTO<List<JobInfoDTO>> fetchAllJob(Long appId) {
        return ResultDTO.success(jobService.fetchAllJob(appId));
    }

    @PostMapping(OpenAPIConstant.QUERY_JOB)
    public ResultDTO<List<JobInfoDTO>> queryJob(@RequestBody JobInfoQuery powerQuery) {
        return ResultDTO.success(jobService.queryJob(powerQuery));
    }

    /***
     * @author wzt
     * @version 1.0.0
     * @description: queryJobByIdList
     * @params [jobIdList]
     * @return tech.powerjob.common.response.ResultDTO<java.util.List < tech.powerjob.common.response.JobInfoDTO>>
     * @time 2025/7/21 11:48
     */
    @PostMapping(OpenAPIConstant.QUERY_JOB_BY_ID_LIST)
    public ResultDTO<List<JobInfoDTO>> queryJobByIdList(@RequestBody List<Long> jobIdList) {
        return ResultDTO.success(jobService.queryJobByIdList(jobIdList));
    }

    @PostMapping(OpenAPIConstant.QUERY_JOB_BY_NAME_LIST)
    public ResultDTO<List<JobInfoDTO>> queryJobByNameList(@RequestBody List<String> jobNameList) {
        return ResultDTO.success(jobService.queryJobByNameList(jobNameList));
    }

    @PostMapping(OpenAPIConstant.DELETE_JOB)
    public ResultDTO<Void> deleteJob(Long jobId, Long appId) {
        checkJobIdValid(jobId, appId);
        jobService.deleteJob(jobId);
        return ResultDTO.success(null);
    }

    /***
     * @author wzt
     * @version 1.0.0
     * @description: deleteJobList
     * @params [jobIdList, appId]
     * @return tech.powerjob.common.response.ResultDTO<java.lang.Void>
     * @time 2025/7/21 11:53
     */
    @PostMapping(OpenAPIConstant.DELETE_JOB_LIST)
//    public ResultDTO<Void> deleteJobList(@RequestBody JobIdListInfo jobIdInfo) {
//        jobIdInfo.getJobIdList().parallelStream().forEach((jobId) -> {
//            checkJobIdValid(jobId, jobIdInfo.getAppId());
//            jobService.deleteJob(jobId);
//        });
//        return ResultDTO.success(null);
//    }

    public ResultDTO<Void> deleteJobList(@RequestBody JobIdListInfo jobIdInfo) {
        int batchSize = 20;
        List<Long> jobIdList = jobIdInfo.getJobIdList();
        for (int i = 0; i < jobIdList.size(); i += batchSize) {
            List<Long> batch = jobIdList.subList(i, Math.min(i + batchSize, jobIdList.size()));
            batch.parallelStream().forEach(jobId -> {
                checkJobIdValid(jobId, jobIdInfo.getAppId());
                jobService.deleteJob(jobId);
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.DISABLE_JOB)
    public ResultDTO<Void> disableJob(Long jobId, Long appId) {
        checkJobIdValid(jobId, appId);
        jobService.disableJob(jobId);
        return ResultDTO.success(null);
    }

    /***
     * @author wzt
     * @version 1.0.0
     * @description: disableJobList
     * @params [jobIdInfo]
     * @return tech.powerjob.common.response.ResultDTO<java.lang.Void>
     * @time 2025/7/21 14:06
     */
    @PostMapping(OpenAPIConstant.DISABLE_JOB_LIST)
//    public ResultDTO<Void> disableJobList(@RequestBody JobIdListInfo jobIdInfo) {
//        jobIdInfo.getJobIdList().parallelStream().forEach((jobId) -> {
//            checkJobIdValid(jobId, jobIdInfo.getAppId());
//            jobService.disableJob(jobId);
//        });
//        return ResultDTO.success(null);
//    }

    public ResultDTO<Void> disableJobList(@RequestBody JobIdListInfo jobIdInfo) {
        int batchSize = 20;
        List<Long> jobIdList = jobIdInfo.getJobIdList();
        for (int i = 0; i < jobIdList.size(); i += batchSize) {
            List<Long> batch = jobIdList.subList(i, Math.min(i + batchSize, jobIdList.size()));
            batch.parallelStream().forEach(jobId -> {
                checkJobIdValid(jobId, jobIdInfo.getAppId());
                jobService.disableJob(jobId);
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.ENABLE_JOB)
    public ResultDTO<Void> enableJob(Long jobId, Long appId) {
        checkJobIdValid(jobId, appId);
        jobService.enableJob(jobId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.RUN_JOB)
    public ResultDTO<Long> runJob(Long appId, Long jobId, @RequestParam(required = false) String instanceParams, @RequestParam(required = false) Long delay) {
        RunJobRequest request = new RunJobRequest().setAppId(appId).setJobId(jobId).setInstanceParams(instanceParams).setDelay(delay);
        return runJob2(request);
    }

    @PostMapping(OpenAPIConstant.RUN_JOB2)
    public PowerResultDTO<Long> runJob2(@RequestBody RunJobRequest runJobRequest) {
        checkJobIdValid(runJobRequest.getJobId(), runJobRequest.getAppId());
        return PowerResultDTO.s(jobService.runJob(runJobRequest.getAppId(), runJobRequest));
    }
	
	@PostMapping(OpenAPIConstant.RUN_JOB_LIST)
    public ResultDTO<List<Long>> runJobList(@RequestBody List<RunJobIdListInfo> runJobIdListInfoList) {
        List<Long> jobList = new ArrayList<>();
        int batchSize = 20;
        for (int i = 0; i < runJobIdListInfoList.size(); i += batchSize) {
            List<RunJobIdListInfo> batch = runJobIdListInfoList.subList(i, Math.min(i + batchSize, runJobIdListInfoList.size()));
            batch.parallelStream().forEach(runJobIdListInfo -> {
                checkJobIdValid(runJobIdListInfo.getJobId(), runJobIdListInfo.getAppId());
                RunJobRequest runJobRequest = new RunJobRequest().setJobId(runJobIdListInfo.getJobId()).setInstanceParams(runJobIdListInfo.getInstanceParams()).setDelay(runJobIdListInfo.getDelay());
                long job = jobService.runJob(runJobIdListInfo.getAppId(), runJobRequest);
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                }
                synchronized (jobList) {
                    jobList.add(job);
                }
            });
        }
        return ResultDTO.success(jobList);
    }

    /* ************* Instance 区 ************* */

    @PostMapping(OpenAPIConstant.STOP_INSTANCE)
    public ResultDTO<Void> stopInstance(Long instanceId, Long appId) {
        checkInstanceIdValid(instanceId, appId);
        instanceService.stopInstance(appId, instanceId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.CANCEL_INSTANCE)
    public ResultDTO<Void> cancelInstance(Long instanceId, Long appId) {
        checkInstanceIdValid(instanceId, appId);
        instanceService.cancelInstance(appId, instanceId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.RETRY_INSTANCE)
    public ResultDTO<Void> retryInstance(Long instanceId, Long appId) {
        checkInstanceIdValid(instanceId, appId);
        instanceService.retryInstance(appId, instanceId);
        return ResultDTO.success(null);
    }

    /***
     * @author wzt
     * @version 1.0.0
     * @description: retryInstanceList
     * @params [retryInstanceListInfo]
     * @return tech.powerjob.common.response.ResultDTO<java.lang.Void>
     * @time 2025/7/21 14:33
     */
    @PostMapping(OpenAPIConstant.RETRY_INSTANCE_LIST)
    public ResultDTO<Void> retryInstanceList(@RequestBody RetryInstanceListInfo retryInstanceListInfo) {
        retryInstanceListInfo.getInstanceIdList().stream().forEach((retryInstanceId) -> {
            checkInstanceIdValid(retryInstanceId, retryInstanceListInfo.getAppId());
            instanceService.retryInstance(retryInstanceListInfo.getAppId(), retryInstanceId);
        });
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.FETCH_INSTANCE_STATUS)
    public ResultDTO<Integer> fetchInstanceStatus(Long instanceId) {
        InstanceStatus instanceStatus = instanceService.getInstanceStatus(instanceId);
        return ResultDTO.success(instanceStatus.getV());
    }

    @PostMapping(OpenAPIConstant.FETCH_INSTANCE_INFO)
    public ResultDTO<InstanceInfoDTO> fetchInstanceInfo(Long instanceId) {
        return ResultDTO.success(instanceService.getInstanceInfo(instanceId));
    }

    @PostMapping(OpenAPIConstant.QUERY_INSTANCE)
    public ResultDTO<PageResult<InstanceInfoDTO>> queryInstance(@RequestBody InstancePageQuery powerQuery) {
        return ResultDTO.success(instanceService.queryInstanceInfo(powerQuery));
    }

    @PostMapping(OpenAPIConstant.QUERY_INSTANCE_LIST)
    public ResultDTO<List<InstanceInfoDTO>> queryByJobIdList(@RequestBody List<Long> jobIdList) {
        return ResultDTO.success(instanceService.selectByJobIdList(jobIdList));
    }

    /* ************* Workflow 区 ************* */

    @PostMapping(OpenAPIConstant.SAVE_WORKFLOW)
    public ResultDTO<Long> saveWorkflow(@RequestBody SaveWorkflowRequest request) {
        return ResultDTO.success(workflowService.saveWorkflow(request));
    }

    @PostMapping(OpenAPIConstant.COPY_WORKFLOW)
    public ResultDTO<Long> copy(Long workflowId, Long appId) {
        return ResultDTO.success(workflowService.copyWorkflow(workflowId, appId));
    }


    @PostMapping(OpenAPIConstant.FETCH_WORKFLOW)
    public ResultDTO<WorkflowInfoVO> fetchWorkflow(Long workflowId, Long appId) {
        WorkflowInfoDO workflowInfoDO = workflowService.fetchWorkflow(workflowId, appId);
        return ResultDTO.success(WorkflowInfoVO.from(workflowInfoDO));
    }

    @PostMapping(OpenAPIConstant.DELETE_WORKFLOW)
    public ResultDTO<Void> deleteWorkflow(Long workflowId, Long appId) {
        workflowService.deleteWorkflow(workflowId, appId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.DISABLE_WORKFLOW)
    public ResultDTO<Void> disableWorkflow(Long workflowId, Long appId) {
        workflowService.disableWorkflow(workflowId, appId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.ENABLE_WORKFLOW)
    public ResultDTO<Void> enableWorkflow(Long workflowId, Long appId) {
        workflowService.enableWorkflow(workflowId, appId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.RUN_WORKFLOW)
    public ResultDTO<Long> runWorkflow(Long workflowId, Long appId, @RequestParam(required = false) String initParams, @RequestParam(required = false) Long delay) {
        return ResultDTO.success(workflowService.runWorkflow(workflowId, appId, initParams, delay));
    }

    @PostMapping(OpenAPIConstant.SAVE_WORKFLOW_NODE)
    public ResultDTO<List<WorkflowNodeInfoDO>> saveWorkflowNode(@RequestBody List<SaveWorkflowNodeRequest> request) {
        return ResultDTO.success(workflowService.saveWorkflowNode(request));
    }

    /* ************* Workflow Instance 区 ************* */

    @PostMapping(OpenAPIConstant.STOP_WORKFLOW_INSTANCE)
    public ResultDTO<Void> stopWorkflowInstance(Long wfInstanceId, Long appId) {
        workflowInstanceService.stopWorkflowInstanceEntrance(wfInstanceId, appId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.RETRY_WORKFLOW_INSTANCE)
    public ResultDTO<Void> retryWorkflowInstance(Long wfInstanceId, Long appId) {
        workflowInstanceService.retryWorkflowInstance(wfInstanceId, appId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.MARK_WORKFLOW_NODE_AS_SUCCESS)
    public ResultDTO<Void> markWorkflowNodeAsSuccess(Long wfInstanceId, Long nodeId, Long appId) {
        workflowInstanceService.markNodeAsSuccess(appId, wfInstanceId, nodeId);
        return ResultDTO.success(null);
    }

    @PostMapping(OpenAPIConstant.FETCH_WORKFLOW_INSTANCE_INFO)
    public ResultDTO<WorkflowInstanceInfoDTO> fetchWorkflowInstanceInfo(Long wfInstanceId, Long appId) {
        return ResultDTO.success(workflowInstanceService.fetchWorkflowInstanceInfo(wfInstanceId, appId));
    }

    private void checkInstanceIdValid(Long instanceId, Long appId) {
        Long realAppId = cacheService.getAppIdByInstanceId(instanceId);
        if (realAppId == null) {
            throw new IllegalArgumentException("can't find instance by instanceId: " + instanceId);
        }
        if (appId.equals(realAppId)) {
            return;
        }
        throw new IllegalArgumentException("instance is not belong to the app whose appId is " + appId);
    }

    private void checkJobIdValid(Long jobId, Long appId) {
        Long realAppId = cacheService.getAppIdByJobId(jobId);
        // 查不到，说明 jobId 不存在
        if (realAppId == null) {
            throw new IllegalArgumentException("can't find job by jobId: " + jobId);
        }
        // 不等，说明该job不属于该app，无权限操作
        if (!appId.equals(realAppId)) {
            throw new IllegalArgumentException("this job is not belong to the app whose appId is " + appId);
        }
    }
}
