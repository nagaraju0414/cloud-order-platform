# Deploy Cloud Order Platform to AWS with GitHub Actions

This guide migrates the Kubernetes deployment from GKE/Artifact Registry to EKS/ECR. It uses GitHub Actions OIDC for short-lived AWS credentials, builds the services that currently have Kubernetes Deployments, pushes immutable commit-tagged images, and rolls them out to EKS.

## Target architecture

| Current GCP piece | AWS equivalent |
| --- | --- |
| GKE | Amazon EKS |
| Artifact Registry | Amazon ECR |
| GCE Ingress | AWS Load Balancer Controller + ALB |
| GCP workload identity annotation | EKS Pod Identity or IRSA |
| Google Secret Manager | AWS Secrets Manager / Systems Manager Parameter Store |
| DynamoDB | Keep Amazon DynamoDB; use the AWS regional endpoint |
| Kafka on Kubernetes | Prefer Amazon MSK; a StatefulSet is suitable only for a disposable demo |

The repo currently has Kubernetes Deployments and Dockerfiles for `api-gateway`, `order-service`, `inventory-service`, and `config-server`. `cloudbuild.yaml` currently builds and deploys only `order-service`. Payment, notification, and order-query services are not included in the existing Kubernetes deployment workflow; add their Dockerfiles, manifests, and build steps before including them in this pipeline.

## 1. Prepare AWS resources

Choose the AWS account and region. The GCP config uses `asia-south1`; the AWS Mumbai region is `ap-south-1`. Confirm your account has EKS, EC2, ELB, and ECR quotas/capacity for that region.

Install and configure AWS CLI v2, `eksctl`, `kubectl`, Docker, and Helm locally. Configure AWS CLI with an administrator/bootstrap identity for one-time infrastructure setup (do not put those credentials in GitHub).

```powershell
$env:AWS_REGION = "ap-south-1"
$env:CLUSTER_NAME = "cloud-order-platform"
aws sts get-caller-identity
```

Create an EKS cluster with a managed node group. The command below is a learning/dev starting point; select node size/count and private networking to match your budget and availability needs. `eksctl` creates supporting VPC and IAM resources if you do not supply them.

```powershell
eksctl create cluster `
  --name $env:CLUSTER_NAME `
  --region $env:AWS_REGION `
  --nodes 2 `
  --node-type t3.medium `
  --managed

aws eks update-kubeconfig --region $env:AWS_REGION --name $env:CLUSTER_NAME
kubectl get nodes
```

For production, use private worker nodes in at least two AZs, controlled egress, encryption, cluster logging, autoscaling, and managed add-ons. The public ALB is the only internet entry point; do not expose service NodePorts publicly.

Create one ECR repository for each deployed service:

```powershell
$services = @("api-gateway", "order-service", "inventory-service", "config-server")
foreach ($service in $services) {
  aws ecr create-repository --repository-name "cloud-order/$service" --image-scanning-configuration scanOnPush=true --region $env:AWS_REGION
}
```

If a repository already exists, `create-repository` returns `RepositoryAlreadyExistsException`; that is harmless. Add a lifecycle policy to expire old commit images after choosing a retention period.

## 2. Install the AWS Load Balancer Controller

The existing `k8s/api-gateway/ingress.yaml` uses the GKE-only `kubernetes.io/ingress.class: gce` annotation. EKS needs the AWS Load Balancer Controller and an ALB ingress configuration. Follow AWS's current [Helm installation procedure](https://docs.aws.amazon.com/eks/latest/userguide/lbc-helm.html), including its controller IAM role/policy and cluster OIDC or Pod Identity setup. Then change the ingress manifest to the AWS version shown below. AWS recommends this controller for reconciling EKS Ingress and Service resources. [AWS Load Balancer Controller docs](https://docs.aws.amazon.com/eks/latest/best-practices/load-balancing.html)

Example HTTP ingress (add a DNS hostname and TLS certificate ARN for real use):

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: cloud-order-ingress
  namespace: cloud-order
  annotations:
    alb.ingress.kubernetes.io/scheme: internet-facing
    alb.ingress.kubernetes.io/target-type: ip
    alb.ingress.kubernetes.io/listen-ports: '[{"HTTP":80}]'
spec:
  ingressClassName: alb
  rules:
    - http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: api-gateway
                port:
                  number: 8085
```

The ALB provisions after the ingress is applied. For HTTPS, create/import an ACM certificate in the same region, add its ARN as `alb.ingress.kubernetes.io/certificate-arn`, configure an HTTPS listener, and point Route 53 (or your DNS provider) to the ALB. Use a security group limited to required listener ports.

## 3. Migrate GCP and local-only application configuration

Do these before considering the migration complete:

1. `order-service/src/main/java/com/cloudorder/order/service/SecretService.java` hard-codes GCP project `cloud-order-platform` and calls Google Secret Manager. Replace this with AWS Secrets Manager (AWS SDK v2 and the pod's IAM role), or remove the check if it is not needed. Remove the Google Secret Manager dependency if no longer used. Do not replace it with an AWS access key in a Kubernetes Secret.
2. `k8s/order-service/service-account.yaml` has a GKE workload identity annotation. Remove it and bind an EKS Pod Identity association or IRSA role with only the required DynamoDB table and secret permissions. Repeat for any other workload that accesses AWS APIs.
3. `k8s/config/configmap.yaml` currently points to `DYNAMODB_ENDPOINT=http://dynamodb:8000`, which is DynamoDB Local, and the repo deploys a local DynamoDB pod. For AWS, remove the local DynamoDB Deployment/Service from the production overlay and configure the AWS region/table with no local endpoint. Ensure the table exists and its key schema matches the application.
4. Point Kafka clients to a reachable broker. For production use MSK (prefer private connectivity and TLS/SASL); update `KAFKA_BOOTSTRAP_SERVERS` and security settings. The current Kafka manifests are a single in-cluster demo broker with local storage and are not a production MSK replacement.
5. Ensure all service names and Spring profiles agree across Config Server, ConfigMaps, and deployments. In particular, the current GKE deployments set `SPRING_PROFILES_ACTIVE=kubernetes`, while the shared ConfigMap says `docker`.

Use separate Kubernetes overlays or environment-specific ConfigMaps/Secrets so AWS endpoints are not mixed into local/GCP configuration. Store credentials in Secrets Manager and mount or fetch them using workload identity; never commit secret values.

## 4. Set up GitHub OIDC access (no long-lived AWS keys)

In IAM, create an OIDC identity provider for `https://token.actions.githubusercontent.com` with audience `sts.amazonaws.com` (if one does not already exist). Create a deploy role whose trust policy restricts `sub` to this repository and the deployment branch. GitHub's OIDC flow requires `id-token: write`; AWS recommends short-lived OIDC credentials over static access keys. [GitHub OIDC for AWS](https://docs.github.com/en/actions/how-tos/secure-your-work/security-harden-deployments/oidc-in-aws) · [AWS credentials action](https://github.com/aws-actions/configure-aws-credentials)

Example trust policy; replace account, org, repo, and branch:

```json
{
  "Version": "2012-10-17",
  "Statement": [{
    "Effect": "Allow",
    "Principal": { "Federated": "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com" },
    "Action": "sts:AssumeRoleWithWebIdentity",
    "Condition": {
      "StringEquals": {
        "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
        "token.actions.githubusercontent.com:sub": "repo:YOUR_ORG/cloud-order-platform:ref:refs/heads/main"
      }
    }
  }]
}
```

Attach a permissions policy to the GitHub role that allows only:

- ECR auth token retrieval (`ecr:GetAuthorizationToken`, which uses `Resource: "*"`), and push operations on the four named ECR repository ARNs.
- `eks:DescribeCluster` on this cluster.
- Kubernetes access to the `cloud-order` namespace, configured through EKS access entries/access policies or the cluster's supported access mechanism. Grant namespace-scoped edit/deploy permissions rather than cluster-admin where possible.

Do not attach broad administrator access. Keep separate identities for infrastructure provisioning and application deployment. Workload IAM roles (DynamoDB/Secrets Manager/MSK access) are separate from this GitHub deploy role.

## 5. Add GitHub repository variables

Under **Settings → Secrets and variables → Actions → Variables**, add:

| Variable | Example |
| --- | --- |
| `AWS_REGION` | `ap-south-1` |
| `AWS_ACCOUNT_ID` | `123456789012` |
| `EKS_CLUSTER_NAME` | `cloud-order-platform` |
| `AWS_DEPLOY_ROLE_ARN` | `arn:aws:iam::123456789012:role/cloud-order-github-deploy` |

These values are identifiers, not credentials. Do not create AWS access-key GitHub secrets for this workflow.

## 6. Add the GitHub Actions workflow

Create `.github/workflows/deploy-aws.yml`. This workflow builds the four currently deployed applications, logs in with GitHub OIDC, pushes images tagged with the commit SHA, applies Kubernetes manifests, updates the image references, and waits for rollout completion.

```yaml
name: Build and deploy to EKS

on:
  push:
    branches: [main]
    paths:
      - 'api-gateway/**'
      - 'order-service/**'
      - 'inventory-service/**'
      - 'config-server/**'
      - 'k8s/**'
      - '.github/workflows/deploy-aws.yml'
  workflow_dispatch:

permissions:
  contents: read
  id-token: write

concurrency:
  group: cloud-order-production
  cancel-in-progress: false

jobs:
  deploy:
    runs-on: ubuntu-latest
    environment: production
    env:
      AWS_REGION: ${{ vars.AWS_REGION }}
      AWS_ACCOUNT_ID: ${{ vars.AWS_ACCOUNT_ID }}
      EKS_CLUSTER_NAME: ${{ vars.EKS_CLUSTER_NAME }}
    steps:
      - name: Check out source
        uses: actions/checkout@v4

      - name: Configure AWS credentials with OIDC
        uses: aws-actions/configure-aws-credentials@v4
        with:
          role-to-assume: ${{ vars.AWS_DEPLOY_ROLE_ARN }}
          aws-region: ${{ vars.AWS_REGION }}

      - name: Log in to Amazon ECR
        id: ecr
        uses: aws-actions/amazon-ecr-login@v2

      - name: Set up Java
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '17'
          cache: maven

      - name: Build API Gateway
        working-directory: api-gateway
        run: ./gradlew --no-daemon clean bootJar

      - name: Build Order Service
        run: bash order-service/gradlew -p order-service clean bootJar -x test

      - name: Build Inventory Service
        working-directory: inventory-service
        run: ./gradlew --no-daemon clean bootJar

      - name: Build Config Server
        working-directory: config-server
        run: ./gradlew --no-daemon clean bootJar

      - name: Build and push images
        shell: bash
        run: |
          set -euo pipefail
          registry="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
          tag="${GITHUB_SHA}"
          for service in api-gateway order-service inventory-service config-server; do
            image="${registry}/cloud-order/${service}:${tag}"
            docker build --pull -t "${image}" "${service}"
            docker push "${image}"
          done

      - name: Configure kubectl
        run: aws eks update-kubeconfig --name "$EKS_CLUSTER_NAME" --region "$AWS_REGION"

      - name: Apply Kubernetes resources and deploy images
        shell: bash
        run: |
          set -euo pipefail
          kubectl apply -f k8s/namespace/cloud-order-namespace.yaml
          kubectl apply -f k8s/config/configmap.yaml
          kubectl apply -f k8s/config/secret.yaml
          kubectl apply -f k8s/config-server/
          kubectl apply -f k8s/order-service/
          kubectl apply -f k8s/inventory-service/
          kubectl apply -f k8s/api-gateway/
          kubectl -n cloud-order set image deployment/api-gateway api-gateway="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/cloud-order/api-gateway:${GITHUB_SHA}"
          kubectl -n cloud-order set image deployment/order-service order-service="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/cloud-order/order-service:${GITHUB_SHA}"
          kubectl -n cloud-order set image deployment/inventory-service inventory-service="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/cloud-order/inventory-service:${GITHUB_SHA}"
          kubectl -n cloud-order set image deployment/config-server config-server="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/cloud-order/config-server:${GITHUB_SHA}"
          kubectl -n cloud-order rollout status deployment/config-server --timeout=180s
          kubectl -n cloud-order rollout status deployment/order-service --timeout=180s
          kubectl -n cloud-order rollout status deployment/inventory-service --timeout=180s
          kubectl -n cloud-order rollout status deployment/api-gateway --timeout=180s
```

Workflow notes:

- Verify the Gradle wrapper and Docker build context work as written. Existing Dockerfiles copy `build/libs/*.jar` for Gradle apps and a specifically named Maven JAR for order service.
- The current order service Dockerfile expects `order-service-0.0.1-SNAPSHOT.jar`; confirm the Maven build produces that exact file.
- Before first production run, replace `k8s/config/secret.yaml` placeholders. Prefer not to apply a committed generic Secret at all: create the needed Kubernetes Secret from an approved secret manager flow or use Secrets Store CSI Driver. The checked-in values are `CHANGE_ME`.
- Ensure the EKS cluster grants the GitHub role Kubernetes permissions. AWS authentication alone does not imply Kubernetes authorization.
- The workflow applies all manifests in each service folder. Remove or adjust any GKE-only resource/annotation, and exclude local Kafka/DynamoDB manifests from production deploys.
- Pin third-party actions to full commit SHAs under your organization's supply-chain policy. The major-version tags above are readable examples.

## 7. First deployment and verification

1. Complete AWS infrastructure, ECR repositories, ALB controller, application config, and GitHub OIDC setup.
2. Confirm the `production` GitHub environment and the deploy role ARN variable exist.
3. Push to `main` or use **Actions → Build and deploy to EKS → Run workflow**.
4. Watch the job. Then check:

```bash
kubectl get pods,svc,ingress -n cloud-order
kubectl rollout history deployment/order-service -n cloud-order
kubectl logs deployment/order-service -n cloud-order --tail=100
```

Wait for an ALB hostname in `kubectl get ingress -n cloud-order`, then call the API Gateway health endpoint (the exact path depends on the app's actuator/security config). Check pod logs and events if a rollout stalls. For rollback, use `kubectl rollout undo deployment/<name> -n cloud-order`; for a durable rollback, redeploy a prior immutable image tag through the workflow.

## 8. GCP cleanup and migration checks

Keep GCP running until AWS is verified and data is migrated. For DynamoDB, confirm whether AWS is already the source of truth; the AWS profile and SDK usage in the repo suggest AWS DynamoDB is already intended. If GCP data exists, plan an explicit export/import and validate records before switching traffic. Check DNS TTLs and use a controlled cutover. After sign-off, remove GKE, Artifact Registry, and Cloud Build resources through their owning IaC state; do not destroy resources based only on this guide.

## References

- [GitHub Actions OIDC to AWS](https://docs.github.com/en/actions/how-tos/secure-your-work/security-harden-deployments/oidc-in-aws)
- [Configure AWS Credentials action](https://github.com/aws-actions/configure-aws-credentials)
- [Install AWS Load Balancer Controller with Helm](https://docs.aws.amazon.com/eks/latest/userguide/lbc-helm.html)
- [EKS load balancing best practices](https://docs.aws.amazon.com/eks/latest/best-practices/load-balancing.html)
- [EKS access entries](https://docs.aws.amazon.com/eks/latest/userguide/access-entries.html)
