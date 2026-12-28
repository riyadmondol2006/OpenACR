# Cloud backup

WebDAV/Nextcloud, FTP, SFTP, email and folders work right away. Google Drive, Dropbox and OneDrive only let registered apps sign in. A free
registration takes a few minutes. Either enter the id in the app (*Settings › Backup*), or add it to the repository so every build has it.

The return address is the same for all three: `http://127.0.0.1:53682/`

## Google Drive

1. [Google Cloud console](https://console.cloud.google.com/): create a project and enable the *Google Drive API*.
2. *Google Auth Platform*: fill in the app name, choose *External*, and add the scope `.../auth/drive.file`. OpenACR can then only see files it created.
3. *Audience › Publish app*. In testing mode Google ends every sign-in after seven days.
4. *Clients › Create client › Desktop app*. Note the client ID and client secret.

Repository secrets: `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`

## Dropbox

1. [Dropbox app console](https://www.dropbox.com/developers/apps): *Create app › Scoped access › App folder*.
2. *Permissions*: `files.content.write`, `files.content.read`, `files.metadata.read`, `account_info.read`.
3. *Settings › Redirect URIs*: the address above. Note the app key.

Repository secret: `DROPBOX_APP_KEY`

## OneDrive

1. [Microsoft Entra admin centre](https://entra.microsoft.com/): *App registrations › New registration*, accounts in any directory and personal accounts.
2. *Authentication › Add a platform › Mobile and desktop applications*, and allow public client flows. The page refuses the address above, so open
   *Manifest* and add `"http://127.0.0.1:53682/"` to the reply addresses of type `InstalledClient` (`publicClient.redirectUris`).
3. *API permissions*: `Files.ReadWrite.AppFolder`, `offline_access`. Note the application (client) ID.

Repository secret: `ONEDRIVE_CLIENT_ID`

## Email

Most services need an app password: [Google](https://myaccount.google.com/apppasswords), [Yahoo](https://login.yahoo.com/account/security).
Mailboxes usually refuse attachments above 20 to 25 MB, which is several hours of a call.
