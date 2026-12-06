; Removes Explorer's "Open in Orknux" entry, which the app writes on every start
; (src/open-with.js), keyed by the package's app id so the server's app and
; Orknux Client each remove only their own.
!macro customUnInstall
  DeleteRegKey HKCU "Software\Classes\*\shell\${APP_ID}"
!macroend
