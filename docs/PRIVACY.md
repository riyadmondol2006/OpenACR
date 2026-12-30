# Privacy

OpenACR has no server, no account, no advertising and no trackers. Recordings, names, numbers, places and transcripts stay on the phone.

It goes online only for these things:

| When | Where to | What is sent |
|---|---|---|
| Looking for updates (once a day, can be switched off) | api.github.com | nothing about you or the phone |
| Downloading a speech model you chose | huggingface.co, github.com | nothing |
| Opening the map | tile.openstreetmap.org | which map squares are visible |
| Turning a place into an address (location tags are off by default) | the phone's own geocoder | the coordinates |
| A backup you set up | the service you chose | your recordings, encrypted first if you want that |

Passwords and sign-in tokens are encrypted with a key in the phone's key store. Android's own cloud backup is switched off for the app.

## Permissions

| Permission | Why |
|---|---|
| Microphone | your voice |
| Phone, call log | when a call starts, with which number, and which calls were missed |
| Contacts | names instead of numbers |
| Notification access | noticing calls in apps, and who is calling. Only call notifications are looked at |
| Accessibility service | the only way Android lets an app listen during a call without the engine. It is told when a calling app opens its screen, nothing else. If you use the engine, OpenACR switches this on by itself while the engine is off, and off again afterwards |
| Show over other apps | the floating button, if you turn it on |
| Location | place tags, if you turn them on |
| Install apps | updating itself |
| Secure settings | granted by the engine: switching its own services and wireless debugging back on |

## The law

In many places everyone on a call has to know about the recording or agree to it. OpenACR always shows when it records and cannot be hidden. What you
record, keep and share is your responsibility.
