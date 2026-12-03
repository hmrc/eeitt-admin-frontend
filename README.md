# eeitt-admin-frontend

This service is an administrative tool for supporting and debugging the EEITTS teams applications.

You must also run the gform micro-service in order to make use of all of the functionality in this application.

## Running locally

### Signing in

Sign in via this form http://localhost:8471/test-only/sign-in

Enter any value to Principal field and use this Redirect Url:

```
http://localhost/eeitt-admin-frontend
```

| Resource Type        | Resource Locations | Action |
|----------------------|--------------------|--------|
| eeitt-admin-frontend | *                  | *      |

### Refreshing deployment templates

**Refresh Cache** uses the last complete snapshot from the admin app's MongoDB
when the cache is not already in memory. It checks `main` using the saved ETag
and downloads only files with a new path or blob SHA. A failed refresh leaves
the last complete snapshot available.

Use **Reset cache** for recovery if a normal refresh does not help. Reset
clears the shared snapshot without contacting GitHub. Click **Refresh Cache**
afterwards to download all templates again. Neither action deploys or deletes
any live forms.

### License

This code is open source software licensed under the [Apache 2.0 License]("http://www.apache.org/licenses/LICENSE-2.0.html")
