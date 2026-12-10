$ErrorActionPreference = "Stop"
$java = "C:\Users\honor\.jdks\jbr-17.0.14\bin\java.exe"
$work = "I:\bfcode\AiAgentDemo"
$p = Start-Process -FilePath $java `
    -ArgumentList @('-jar', 'target\aiagent-0.0.1-SNAPSHOT.jar', '--spring.profiles.active=law') `
    -WorkingDirectory $work `
    -RedirectStandardOutput "$work\logs\acceptance-agent.out.log" `
    -RedirectStandardError "$work\logs\acceptance-agent.err.log" `
    -PassThru
Set-Content -Path "$work\logs\acceptance-agent.pid" -Value $p.Id -Encoding ascii
Write-Output "PID=$($p.Id)"
Start-Sleep -Seconds 3
$p.Refresh()
Write-Output "HAS_EXITED=$($p.HasExited)"
