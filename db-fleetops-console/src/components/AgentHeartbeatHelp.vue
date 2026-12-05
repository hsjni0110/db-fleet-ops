<template>
  <el-alert class="page-alert" type="info" :closable="false" show-icon
    title="Agent 상태는 조회 시점에 받은 heartbeat를 기준으로 표시합니다.">
    heartbeat는 Agent가 서버에 보내는 생존 신호입니다. 마지막 신호를 받은 뒤 60초 이상 지났거나
    기록이 없으면 OFFLINE(미연결)입니다. 새 신호를 받으면 ONLINE(연결)으로 돌아옵니다.
    OFFLINE만으로 컴퓨터가 꺼졌다고 단정할 수는 없습니다. 네트워크 문제일 수도 있습니다.
    DISABLED(비활성)는 관리자가 사용을 막은 상태입니다. 최신 상태는 새로고침으로 확인하세요.
  </el-alert>
</template>
