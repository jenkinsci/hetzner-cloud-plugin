<!--
     Copyright 2021 https://dnation.cloud

 Licensed under the Apache License, Version 2.0 (the "License");
 you may not use this file except in compliance with the License.
 You may obtain a copy of the License at

          http://www.apache.org/licenses/LICENSE-2.0

 Unless required by applicable law or agreed to in writing, software
 distributed under the License is distributed on an "AS IS" BASIS,
 WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 See the License for the specific language governing permissions and
 limitations under the License.
-->

# Hetzner Cloud Plugin for Jenkins

The Hetzner cloud plugin enables [Jenkins CI](https://www.jenkins.io/) to schedule builds on dynamically provisioned VMs in [Hetzner Cloud](https://www.hetzner.com/cloud).
Servers in Hetzner cloud are provisioned as they are needed, based on labels assigned to them.
Jobs must have same label specified in their configuration in order to be scheduled on provisioned servers.

# Developed by

<a href="https://dNation.cloud/"><img src="https://cdn.ifne.eu/public/icons/dnation.png" width="250" alt="dNationCloud"></a>

## Installation

### Installation from update center

- Open your Jenkins instance in browser (as Jenkins administrator)
- Go to `Manage Jenkins`
- Go to `Manage Plugins`
- Search for _Hetzner Cloud_ under `Available` tab
- Click `Install`
- Jenkins server might require restart after plugin is installed

### Installation from source

- Clone this git repository
- Build with maven `mvn clean package`
- Open your Jenkins instance in browser (as Jenkins administrator)
- Go to `Manage Jenkins`
- Go to `Manage Plugins`
- Click on `Advanced` tab
- Under `Upload Plugin` section, click on `Choose file` button and select `target/hetzner-cloud.hpi` file
- Jenkins server might require restart after plugin is installed

## Configuration

Regardless of configuration method, you will need API token to access your Hetzner Cloud project.
You can read more about creating API token in [official documentation](https://docs.hetzner.cloud/).

### Manual configuration

#### 1. Create credentials for API token

Go to `Dashboard` => `Manage Jenkins` => `Manage credentials` => `Global` => `Add credentials`, choose `Secret text` as a credentials kind:

![add-token](docs/add-token.png)

#### 2. Create cloud

Go to `Dashboard` => `Manage Jenkins` => `Manage Nodes and Clouds` => `Configure Clouds` => `Add a new cloud` and choose `Hetzner` from dropdown menu:

![add-cloud-button](docs/add-hcloud-button.png)

![add-cloud](docs/add-cloud.png)

Name of cloud should match pattern `[a-zA-Z0-9][a-zA-Z\-_0-9]`.


You can use `Test Connection` button to verify that token is valid and that plugin can use Hetzner API.

#### 3. Define server templates

![server-template](docs/server-template.png)


Following attributes are **required** for each server template:

- `Name` - name of template, should match regex `[a-zA-Z0-9][a-zA-Z\-_0-9]`

- `Connection method` this attribute specifies how Jenkins controller will connect to newly provisioned agent. These methods are supported:
  - `Connect as root` - SSH connection to provisioned server will be done as `root` user.
     This is convenient method due to fact, that Hetzner cloud allows us to specify SSH key for `root` user during server creation.
     Once connection is established, Jenkins agent will be launched by non-root user specified in chosen credentials.
     User must already exist.
  - `Connect as user specified in credentials` - again, that user must already be known to server and its `~/.ssh/authorized_keys` must contain public key counterpart of chosen SSH credentials.
     See bellow how server image can pre created using Hashicorp packer, which also can be used to populate public SSH key.

  In both cases, selection of IP address can be specified as one of
    - `Connect using private IPv4 address if available, otherwise using public IPv4 address`
    - `Connect using private IPv4 address if available, otherwise using public IPv6 address`
    - `Connect using public IPv4 address only`
    - `Connect using public IPv6 address only`

  Default SSH port (`22`) can be overridden to other value.
  Agent VM must be configured for such port already, otherwise SSH connection won't be established.

  Optionally, `Port forwarding` lets agent reach services that only Jenkins controller can reach (e.g. package registry in internal network).
  Forwards are requested over agent's SSH connection (SSH remote port forwarding) and live as long as agent is connected.
  - `Port forwards` - one forward per line in format `[bindAddress:]bindPort=targetHost:targetPort`, for example `127.0.0.2:5000=registry.internal.example.com:5000`.
    Agent listens on `bindAddress:bindPort` (default bind address is `127.0.0.1`), connections are opened from Jenkins controller to `targetHost:targetPort`.
  - `Map forwarded host names in /etc/hosts` - when checked (default), `targetHost` is mapped to `bindAddress` in `/etc/hosts` on agent,
    so builds can keep using original host names. `dnsmasq` is reloaded if it is running.

  For bind address other than `127.0.0.1`/`localhost` (e.g. Docker bridge address `172.17.0.1`, so containers on agent can use forward),
  sshd on agent must allow `GatewayPorts clientspecified`. If it does not, plugin enables it in `/etc/ssh/sshd_config.d/`, reloads sshd and reconnects.
  Both `/etc/hosts` and sshd changes require connecting as `root` or as user with password-less `sudo`.
  If any forward can't be established, agent launch fails.

- `Labels` - Labels that identifies jobs that could run on node created from this template.
  Multiple values can be specified when separated by space.
  When no labels are specified and usage mode is set to <strong>Use this node as much as possible</strong>,
  then no restrictions will apply and node will be eligible to execute any job.

- `Usage` - Controls how Jenkins schedules builds on this node.
  - `Use this node as much as possible` - In this mode, Jenkins uses this node freely.
     Whenever there is a build that can be done by using this node, Jenkins will use it.
  - `Only build jobs with label expressions matching this node` - In this mode, Jenkins will only build a project on this node when that project is restricted to certain nodes using a label expression, and that expression matches this node's name and/or labels.
    This allows a node to be reserved for certain kinds of jobs. For example, if you have jobs that run performance tests, you may want them to only run on a specially configured machine,
    while preventing all other jobs from using that machine. To do so, you would restrict where the test jobs may run by giving them a label expression matching that machine.
    Furthermore, if you set the # of executors value to 1, you can ensure that only one performance test will execute at any given time on that machine; no other builds will interfere.

- `Image ID or label expression` - identifier of server image. It could be ID of image (integer) or label expression.
  In case of label expression, it is assumed that expression resolve into exactly one result.
  Either case, image **must have JRE already installed**.
- `Server type` - type of server

- `Location` - The name of location. Please note that datacenter name is no longer [supported per change in cloud](https://docs.hetzner.cloud/changelog#2026-07).
  Several locations can be given as a comma-separated list, for example `fsn1, nbg1, hel1`.
  They are tried in this order, and the next one is used when Hetzner has no capacity for the server type in the current one.
  A location that just had no capacity is tried last for the next 1 to 15 minutes, after which the configured order applies again.
  With `Volume IDs to attach` set, only the first location is used.

These additional attributes can be specified, but are not required:

- `Network` - Network ID (integer) or label expression that resolves into single network. When specified, **private IP address will be used instead of public**,
   so Jenkins controller must be part of same network (or have other means) to communicate with newly created server

- `Firewall` - Firewall ID (integer) or a label expression that resolves into single firewall.
  No support for multiple firewalls is planned.
  If you need to apply multiple rules, combine then into single firewall instance.

- `Prefix` - optional name prefix for provisioned node. Must match regular expression `^[a-z][\w_-]+$`.
  When omitted or if specified value does not match pattern above, then `hcloud` will be used instead.

- `Remote directory` - agent working directory. When omitted, default value of `/home/jenkins` will be used.
  **This path must exist on agent node prior to launch.**

- `Agent JVM options` - Additional JVM options for Jenkins agent

- `Boot deadline minutes` - Maximum amount of time (in minutes) to wait for newly created server to be in `running` state. 

- `Number of Executors`

- `Shutdown policy` - Defines how agent will be shut down after it becomes idle
  - `Removes server after it's idle for period of time` - you can define how many minutes will idle agent kept around
  - `Removes idle server just before current hour of billing cycle completes`

- `Primary IP` - Defines how Primary IP is allocated to the server
  - `Use default behavior` - use Hetzner cloud's default behavior
  - `Allocate primary IPv4 using label selector, fail if none is available` - Primary IP is searched using provided label selector in same location as server. 
     If no address is available or any error occurs, problem is propagated and provisioning of agent will fail.
  - `Allocate primary IPv4 using label selector, ignore any error` - Primary IP is searched using provided label selector in same location as server.
    If no address is available or any error occurs, problem is logged, but provisioning of agent will continue without Primary IP being allocated.

- `Connectivity` - defines how network connectivity will be configured on newly created server
  - `Only private networking will be used` - network ID or labels expression must be provided
  - `Only public networking will be allocated` - public IPv4/IPv6 addresses will be allocated to the server
  - `Only public IPv6 networking will be allocated` - public IPv6 address will be allocated to the server
  - `Configure both private and public networking` - public IPv4/IPv6 addresses will be allocated. Network ID or labels expression must be provided.
  - `Configure both private and public IPv6 networking` - public IPv6 address will be allocated. Network ID or labels expression must be provided.

  Make sure this field is aligned with `Connection method`.

- `Automount volumes` - Auto-mount volumes after attach.

- `Volume IDs to attach` - Volume IDs which should be attached to the Server at the creation time. Volumes must be in the same Location.
  Note that volumes can be mounted into **single server** at the time.

### Environment variables per server template

A server template can define environment variables. They work like the
`Environment variables` node property of a permanent agent: every agent created from the
template gets them, and builds on that agent see them.

In the UI, open the server template, tick `Environment variables` under `Node Properties`
and add the names and values. With Configuration as Code:

```yaml
jenkins:
  clouds:
    - hetzner:
        name: "hcloud-01"
        credentialsId: "hcloud-api-token"
        serverTemplates:
          - name: ubuntu2-cx21
            serverType: cx21
            location: fsn1
            image: name=jenkins
            labelStr: java
            connector:
              root:
                sshCredentialsId: 'ssh-private-key'
            nodeProperties:
              - envVars:
                  env:
                    - key: "FOO"
                      value: "bar"
```

Only environment variables are supported; other node properties are rejected.
Several `envVars` entries in one template are merged into one; for the same name the later entry wins.

**Which agents a change reaches:** an agent copies the variables when it is created.
After you save a changed template, only agents created afterwards have the new values.
Agents that already exist keep their old values, for running builds and for later builds,
until they are removed. To apply a change at once, delete the idle agents of the template.

The values are stored in plain text in the Jenkins configuration, so do not put secrets in them.
Use credentials for secrets.

### Scripted configuration using Groovy

```groovy
import cloud.dnation.jenkins.plugins.hetzner.*
import cloud.dnation.jenkins.plugins.hetzner.launcher.*

def cloudName = "hcloud-01"

def templates = [
        new HetznerServerTemplate("ubuntu20-cx21", "java", "name=ubuntu20-docker", "fsn1", "cx21"),
        new HetznerServerTemplate("ubuntu20-cx31", "java", "name=ubuntu20-docker", "fsn1", "cx31")
]

templates.each { it -> it.setConnector(new SshConnectorAsRoot("my-private-ssh-key")) }

def cloud = new HetznerCloud(cloudName, "hcloud-token", "10", templates)

def jenkins = Jenkins.get()

jenkins.clouds.remove(jenkins.clouds.getByName(cloudName))
jenkins.clouds.add(cloud)
jenkins.save()
```

### Configuration as a code

Here is sample of CasC file

```yaml
---
jenkins:
  clouds:
    - hetzner:
        name: "hcloud-01"
        credentialsId: "hcloud-api-token"
        instanceCapStr: "10"
        serverTemplates:
          - name: ubuntu2-cx21
            serverType: cx21
            remoteFs: /var/lib/jenkins
            location: "fsn1, nbg1"
            image: name=jenkins
            mode: NORMAL
            numExecutors: 1
            placementGroup: "key1=value1&key2=value2"
            connector:
              root:
                sshCredentialsId: 'ssh-private-key'
                sshPort: 1022
                connectionMethod: "default"
            shutdownPolicy: "hour-wrap"
          - name: ubuntu2-cx31
            serverType: cx31
            remoteFs: /var/lib/jenkins
            location: fsn1
            image: name=jenkins
            mode: EXCLUSIVE
            network: subsystem=cd
            labelStr: java
            numExecutors: 3
            placementGroup: "1000656"
            connectivity: "public-only"
            automountVolumes: true
            volumeIds:
              - 12345678
            connector:
              root:
                sshCredentialsId: 'ssh-private-key'
                connectionMethod: "public"
                portForwards: |
                  127.0.0.2:5000=registry.internal.example.com:5000
                updateHostsFile: true
            shutdownPolicy:
              idle:
                idleMinutes: 10
credentials:
  system:
    domainCredentials:
      - credentials:
          - string:
              scope: SYSTEM
              id: "hcloud-api-token"
              description: "Hetzner cloud API token"
              secret: "abcdefg12345678909876543212345678909876543234567"
          - basicSSHUserPrivateKey:
              scope: SYSTEM
              id: "ssh-private-key"
              username: "jenkins"
              privateKeySource:
                directEntry:
                  privateKey: |
                    -----BEGIN OPENSSH PRIVATE KEY-----
                    b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAABFwAAAAdzc2gtcn
                      ... truncated ...
                    baewZMKBL1QECTolAAAADHJrb3NlZ2lAbDQ4MAECAwQFBg==
                    -----END OPENSSH PRIVATE KEY-----
```

### Server details

Plugin is able to report server details for any provisioned node

![server details](docs/server-detail.png)

### Create server image using Packer

It's possible to create images in Hetzner Cloud using Packer.

- Get [Hashicorp Packer](https://www.packer.io/downloads)

- Create image template, see an [example](docs/template.pkr.hcl)

- Build using `packer build -force template.pkr.hcl`
  You should see output similar to this (truncated):
  ```
   ==> Builds finished. The artifacts of successful builds are:
   --> hcloud.jenkins: A snapshot was created: 'ubuntu20-docker' (ID: 537465784)
  ```

### Known limitations

- there is no known way of verifying SSH host keys on newly provisioned VMs
- modification of SSH credentials used to connect to VMs require manual removal of key from project's security settings.
  Plugin will automatically create new SSH key in project after it's removed.
- JRE must already be installed on image that is used to create new server instance.
- The instance cap counts the servers in the project of the cloud that carry the labels of this plugin and
  of the cloud name and are `initializing`, `starting` or `running`, plus the servers that the plugin has
  ordered and that such a listing may not show yet. Servers in other states, like `off`, are not counted
  otherwise. After a cloud is renamed, servers that were created under the old name are no longer counted.
- Sometimes the plugin cannot tell whether an ordered server exists or gets started, for example when the
  response to the create request is lost. It then counts that server until a listing shows it as `running`,
  for one minute at most. A server that appears or starts later than that can make the cap exceeded.
  If the HTTP client repeats a create request on its own and the repeat is refused for good, for example
  with status 403 or 422, the server of the first attempt is not counted until a listing shows it.
- Working directory of agent on newly provisioned server must already exist and must be accessible by
  user used to launch agent

### Common problems

- **Symptom** : Jenkins failed to create new server in cloud because of `Invalid API response : 409`

  **Cause** : SSH key with same signature already exists in project's security settings.

  **Remedy** : Remove offending key from project security settings, it will be automatically created using correct labels.

### How to debug API calls

To enable debug logging for API calls, [configure log recorder](https://www.jenkins.io/doc/book/system-administration/viewing-logs/#logs-in-jenkins) for logger `cloud.dnation.hetznerclient`.

- Go to `Manage Jenkins` => `Log Recorders`
- Click on `Add new log recorder`
- choose any name that make sense for you, like `hetzner-cloud`
- Add logger with name `cloud.dnation.hetznerclient`
- save
- now any headers, request and response body will be logged

![add-log-recorder](docs/add-log-recorder.png)