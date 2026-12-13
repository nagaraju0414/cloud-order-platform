# GKE deployment

This guide deploys the reviewed manifests to the existing `cloud-order` namespace. It does not create or delete the namespace, and it does not delete or replace existing cluster resources. Review the Kafka preflight before applying its StatefulSet.

## Prerequisites

- The five application images must be published to `asia-south1-docker.pkg.dev/cloud-order-platform-517608/cloud-order-platform` with the full Git commit SHA as their tag. The CI workflow currently publishes `${{ github.sha }}` on pushes to `main`; pull requests do not publish images.
- The GKE cluster's node service account must be able to pull from Artifact Registry.
- The `order-service` Kubernetes service account must be linked to an existing GCP service account, and that GCP service account must have Secret Manager access to `order-service-secret`.
- Confirm the cluster has Workload Identity Federation enabled and enough capacity for the declared CPU and memory requests.
- `envsubst`, `gcloud`, and `kubectl` must be available in the shell.

## Connect and preflight

Run from the repository root, using the same checkout whose commit was published:

```bash
gcloud container clusters get-credentials cloud-order-platform-gke \
  --zone asia-south1-a \
  --project cloud-order-platform-517608

kubectl config current-context
kubectl get namespace cloud-order

export IMAGE_TAG="$(git rev-parse HEAD)"
```

Before applying Kafka manifests, inspect the existing resources. The repository retains these legacy files and this guide deliberately excludes them:

- `k8s/kafka/deployment.yaml` — legacy Kafka Deployment; do not apply it alongside the StatefulSet.
- `k8s/kafka/persistent-volume.yaml` — legacy `hostPath` PV; do not apply it on GKE.
- `k8s/config/secret.yaml` — placeholder Secret with `CHANGE_ME` values; do not apply it.

Check whether Kafka resources already exist:

```bash
kubectl get deployment kafka -n cloud-order
kubectl get statefulset kafka -n cloud-order
kubectl get pv kafka-pv
kubectl get storageclass kafka-storage kafka-gke-storage
```

If a Kafka Deployment, old PV, or existing Kafka StatefulSet is present, stop and plan a reviewed migration. This guide does not scale down, delete, or replace any of those resources. The new StatefulSet uses `kafka-gke-storage` so it does not attempt to mutate the old StorageClass.

## Apply reviewed manifests

Apply individual files only. Do not use `kubectl apply -f k8s/` or apply a service directory recursively.

```bash
apply_manifest() {
  envsubst '${IMAGE_TAG}' < "$1" | kubectl apply -f -
}

kubectl apply -f k8s/config/configmap.yaml
kubectl apply -f k8s/kafka/storage-class.yaml
kubectl apply -f k8s/kafka/service.yaml
kubectl apply -f k8s/kafka/statefulset.yaml
kubectl rollout status statefulset/kafka -n cloud-order --timeout=10m

kubectl apply -f k8s/dynamodb/service.yaml
kubectl apply -f k8s/dynamodb/deployment.yaml
kubectl rollout status deployment/dynamodb -n cloud-order --timeout=5m

kubectl apply -f k8s/config-server/service.yaml
apply_manifest k8s/config-server/deployment.yaml
kubectl rollout status deployment/config-server -n cloud-order --timeout=5m

kubectl apply -f k8s/order-service/service-account.yaml
kubectl apply -f k8s/order-service/service.yaml
apply_manifest k8s/order-service/deployment.yaml
kubectl apply -f k8s/order-service/hpa.yaml

kubectl apply -f k8s/inventory-service/service.yaml
apply_manifest k8s/inventory-service/deployment.yaml

kubectl apply -f k8s/payment-service/service.yaml
apply_manifest k8s/payment-service/deployment.yaml

kubectl apply -f k8s/api-gateway/service.yaml
apply_manifest k8s/api-gateway/deployment.yaml
kubectl apply -f k8s/api-gateway/ingress.yaml
```

The `cloud-order` namespace manifest is intentionally not applied: the existing namespace must be preserved. The three legacy files above are intentionally omitted from every command.

## Verify rollout and routing

```bash
kubectl get deployments,statefulsets,pods,services,ingress -n cloud-order
kubectl get pvc -n cloud-order
kubectl get events -n cloud-order --sort-by=.lastTimestamp

kubectl rollout status deployment/config-server -n cloud-order
kubectl rollout status deployment/dynamodb -n cloud-order
kubectl rollout status statefulset/kafka -n cloud-order
kubectl rollout status deployment/order-service -n cloud-order
kubectl rollout status deployment/inventory-service -n cloud-order
kubectl rollout status deployment/payment-service -n cloud-order
kubectl rollout status deployment/api-gateway -n cloud-order

kubectl describe ingress cloud-order-ingress -n cloud-order
kubectl get ingress cloud-order-ingress -n cloud-order
```

Check an application's health locally through the Gateway Service:

```bash
kubectl port-forward service/api-gateway 8085:8085 -n cloud-order
curl --fail http://localhost:8085/actuator/health
```

After the Ingress receives an external IP, send a request through the Gateway route for the application endpoint being checked:

```bash
curl --fail "http://INGRESS_IP/api/v1/orders/"
```

Replace `INGRESS_IP` and the path with the actual Ingress address and a valid application route.
