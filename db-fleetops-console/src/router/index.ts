import { createRouter, createWebHistory } from "vue-router";

import AppLayout from "../layouts/AppLayout.vue";
import DashboardPage from "../pages/DashboardPage.vue";
import DatabaseListPage from "../pages/DatabaseListPage.vue";
import DatabaseDetailPage from "../pages/DatabaseDetailPage.vue";
import OperationJobHistoryPage from "../pages/OperationJobHistoryPage.vue";
import OperationJobsPage from "../pages/OperationJobsPage.vue";
import OperationJobDetailPage from "../pages/OperationJobDetailPage.vue";
import AgentsPage from "../pages/AgentsPage.vue";
import AgentDetailPage from "../pages/AgentDetailPage.vue";
import AlertsPage from "../pages/AlertsPage.vue";
import AlertDetailPage from "../pages/AlertDetailPage.vue";
import ConfigurationProfilesPage from "../pages/ConfigurationProfilesPage.vue";
import ConfigurationDriftsPage from "../pages/ConfigurationDriftsPage.vue";
import RestoreVerificationsPage from "../pages/RestoreVerificationsPage.vue";
import RecoveryVerificationsPage from "../pages/RecoveryVerificationsPage.vue";
import RecoveryVerificationDetailPage from "../pages/RecoveryVerificationDetailPage.vue";
import RecoveryPage from "../pages/RecoveryPage.vue";
import QueryAnalysisPage from "../pages/QueryAnalysisPage.vue";
import ClusterDetailPage from "../pages/ClusterDetailPage.vue";
import SqlEditorPage from "../features/sql-editor/SqlEditorPage.vue";
import WorkloadPage from "../features/workload/WorkloadPage.vue";
import NotFoundPage from "../pages/NotFoundPage.vue";

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: "/",
      component: AppLayout,
      redirect: "/dashboard",
      children: [
        {
          path: "sql-editor",
          component: SqlEditorPage,
          meta: { title: "SQL Editor" },
        },
        {
          path: "workloads",
          component: WorkloadPage,
          meta: { title: "모의 테스트" },
        },
        {
          path: "clusters",
          redirect: (to) => ({ path: "/clusters/topology", query: to.query }),
        },
        ...[
          { section: "ha", title: "HA 정책" },
          { section: "scaling", title: "Auto Scaling" },
          { section: "topology", title: "토폴로지" },
          { section: "transitions", title: "전환 로그" },
        ].map(({ section, title }) => ({
          path: `clusters/${section}`,
          component: ClusterDetailPage,
          meta: { title, clusterSection: section },
        })),
        {
          path: "dashboard",
          name: "Dashboard",
          component: DashboardPage,
          meta: { title: "운영 현황" },
        },
        {
          path: "databases",
          name: "Databases",
          component: DatabaseListPage,
          meta: { title: "데이터베이스 목록" },
        },
        {
          path: "databases/:databaseId",
          name: "DatabaseDetail",
          component: DatabaseDetailPage,
          meta: { title: "데이터베이스 상세" },
        },
        {
          path: "databases/:databaseId/recovery",
          redirect: (to) => ({
            path: `/jobs/recovery/${to.params.databaseId}`,
            query: to.query,
          }),
        },
        {
          path: "jobs/recovery/:databaseId",
          name: "Recovery",
          component: RecoveryPage,
          meta: { title: "복구 작업", navigation: "/jobs/request" },
        },
        {
          path: "databases/:databaseId/investigate",
          name: "Investigation",
          redirect: (to) => ({
            path: `/analysis/queries/${to.params.databaseId}`,
            query: to.query,
          }),
        },
        {
          path: "analysis/queries/:databaseId?",
          component: QueryAnalysisPage,
          meta: { title: "쿼리 분석", navigation: "/analysis/queries" },
        },
        {
          path: "jobs",
          name: "OperationJobs",
          redirect: "/jobs/history",
        },
        {
          path: "jobs/request",
          component: OperationJobsPage,
          meta: { title: "작업 요청", navigation: "/jobs/request" },
        },
        {
          path: "jobs/history",
          component: OperationJobHistoryPage,
          meta: { title: "작업 이력", navigation: "/jobs/history" },
        },
        {
          path: "verifications/configuration/request",
          component: OperationJobsPage,
          meta: {
            title: "설정 점검 요청",
            configurationCheck: true,
            navigation: "/verifications/configuration",
          },
        },
        {
          path: "jobs/:jobId",
          name: "OperationJobDetail",
          component: OperationJobDetailPage,
          meta: { title: "운영 작업 상세", navigation: "/jobs/history" },
        },
        {
          path: "agents",
          name: "Agents",
          component: AgentsPage,
          meta: { title: "실행기 목록" },
        },
        {
          path: "agents/:agentId",
          name: "AgentDetail",
          component: AgentDetailPage,
          meta: { title: "실행기 상세" },
        },
        {
          path: "alerts",
          name: "Alerts",
          component: AlertsPage,
          meta: { title: "운영 알림" },
        },
        {
          path: "alerts/:alertId",
          name: "AlertDetail",
          component: AlertDetailPage,
          meta: { title: "알림 상세" },
        },
        {
          path: "verifications/configuration-profiles",
          alias: "/configuration-profiles",
          name: "ConfigurationProfiles",
          component: ConfigurationProfilesPage,
          meta: {
            title: "설정 기준",
            navigation: "/verifications/configuration-profiles",
          },
        },
        {
          path: "verifications/configuration",
          alias: "/configuration-drifts",
          name: "ConfigurationDrifts",
          component: ConfigurationDriftsPage,
          meta: {
            title: "설정 점검",
            navigation: "/verifications/configuration",
          },
        },
        {
          path: "verifications",
          redirect: "/verifications/recovery",
        },
        {
          path: "verifications/recovery",
          component: RecoveryVerificationsPage,
          meta: { title: "복구 검증", navigation: "/verifications/recovery" },
        },
        {
          path: "verifications/recovery/:databaseId/:runId",
          component: RecoveryVerificationDetailPage,
          meta: { title: "복구 검증", navigation: "/verifications/recovery" },
        },
        {
          path: "verifications/backup",
          alias: ["/backup-verifications", "/restore-verifications"],
          name: "RestoreVerifications",
          component: RestoreVerificationsPage,
          meta: { title: "백업 검증", navigation: "/verifications/backup" },
        },
      ],
    },
    {
      path: "/:pathMatch(.*)*",
      name: "NotFound",
      component: NotFoundPage,
    },
  ],
});
