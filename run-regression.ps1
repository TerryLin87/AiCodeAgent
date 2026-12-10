$ErrorActionPreference = "Stop"
.\mvnw.cmd test "-Dtest=CallRelationServiceTest,ContextCompressorTest,ErrorHandlerServiceTest,HybridSearchServiceTest,LegalConsultationMemoryTest,ToolCallGuardTest,UserStateTrackerTest,SubAgentRoutingServiceTest,YuandianLawSourceTest" -DfailIfNoTests=false -q
Write-Output "EXITCODE=$LASTEXITCODE"
