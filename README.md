# AuthGoogle

Android library for SaveAnOwl Google sign-in using Credential Manager.
Publish as pro.progr:auth-google:0.1.0-alpha to the AuthGoogle repository.
Requires AuthKit 0.1.1-alpha, AuthApi, PersonalCrypto and Diagnostics.

Create Android OAuth clients for the package name and SHA-1 of each signing key,
and a Web application OAuth client. Pass the Web client ID to GoogleAuthConfig;
keep server credentials on the server. The key service must implement
POST auth/google and POST auth/google/delete. See the accompanying backend instructions.

GoogleAuthController is an application-scoped controller. Call signIn/activity,
deleteAccount/activity or logout and observe ui. Configure onAccountDeleted to
clear app databases and preferences after successful server deletion.
