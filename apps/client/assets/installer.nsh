!macro customInstall
  WriteRegStr SHCTX "Software\Classes\concord" "" "URL:Concord"
  WriteRegStr SHCTX "Software\Classes\concord" "URL Protocol" ""
  WriteRegStr SHCTX "Software\Classes\concord\DefaultIcon" "" '"$INSTDIR\Concord.exe",0'
  WriteRegStr SHCTX "Software\Classes\concord\shell\open\command" "" '"$INSTDIR\Concord.exe" -- "%1"'
!macroend

!macro customUnInstall
  ReadRegStr $0 SHCTX "Software\Classes\concord\shell\open\command" ""
  ${If} $0 == '"$INSTDIR\Concord.exe" -- "%1"'
    DeleteRegKey SHCTX "Software\Classes\concord"
  ${EndIf}
!macroend
