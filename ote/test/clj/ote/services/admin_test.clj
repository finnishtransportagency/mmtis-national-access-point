(ns ote.services.admin-test
  (:require [ote.services.admin :as admin]
            [ote.util.email-template :as email-template]
            [ote.db.transport-service :as t-service]
            [ote.db.auditlog :as auditlog]
            [specql.core :refer [fetch]]
            [clojure.test :as t :refer [deftest is]]
            [ote.test :refer [system-fixture http-get http-post http-delete]]
            [clojure.test.check.generators :as gen]
            [com.stuartsierra.component :as component]
            [ote.db.service-generators :as s-generators]
            [ote.services.transport :as transport-service]))

(t/use-fixtures :each
                (system-fixture
                  :admin (component/using (admin/->Admin (:nap nil))
                                          [:http :db :email])
                  :transport (component/using
                               (transport-service/->TransportService
                                 (:nap nil))
                               [:http :db])))

(deftest test-user-list-normaluser
  (let [result (try (http-get (:user-id-normal @ote.test/user-db-ids-atom)
                               "admin/user?type=any&search=napoteadmin")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 403 (:status result))
        "Ensure normal user not allowed to query users")))

(deftest test-user-list-all
  (let [users (:transit (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                                  "admin/user"))]
    (is (= 2 (count users)))))

(defn- wait-for-outbox [expected-count]
  (loop [attempts-left 100]
    (when (and (not= expected-count (count @ote.test/outbox))
               (pos? attempts-left))
      (Thread/sleep 20)
      (recur (dec attempts-left))))
  @ote.test/outbox)

(deftest system-permanent-shutdown-notice-requires-admin
  (let [result (try
                 (http-post (:user-id-normal @ote.test/user-db-ids-atom)
                            "admin/system-permanent-shutdown-notice?dry-run=true"
                            nil)
                 (catch clojure.lang.ExceptionInfo e
                   (ex-data e)))]
    (is (= 403 (:status result)))
    (is (empty? @ote.test/outbox))))

(deftest system-permanent-shutdown-notice-dry-run
  (let [response (http-post (:user-id-admin @ote.test/user-db-ids-atom)
                            "admin/system-permanent-shutdown-notice?dry-run=true"
                            nil)]
    (is (= 200 (:status response)))
    (is (= :dry-run (get-in response [:transit :mode])))
    (is (pos? (get-in response [:transit :recipient-count])))
    (is (false? (get-in response [:transit :sending?])))
    (is (empty? @ote.test/outbox))))

(deftest system-permanent-shutdown-notice-rejects-invalid-dry-run
  (doseq [path ["admin/system-permanent-shutdown-notice?dry-run=tru"
                "admin/system-permanent-shutdown-notice?dry-run="]]
    (let [result (try
                   (http-post (:user-id-admin @ote.test/user-db-ids-atom) path nil)
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e)))]
      (is (= 400 (:status result)))))
  (is (empty? @ote.test/outbox)))

(deftest system-permanent-shutdown-notice-rejects-blank-test-recipient
  (let [result (try
                 (http-post (:user-id-admin @ote.test/user-db-ids-atom)
                            "admin/system-permanent-shutdown-notice?test-recipient="
                            nil)
                 (catch clojure.lang.ExceptionInfo e
                   (ex-data e)))]
    (is (= 400 (:status result)))
    (is (empty? @ote.test/outbox))))

(deftest system-permanent-shutdown-notice-test-recipient
  (let [recipient "shutdown-test@example.com"
        response (http-post (:user-id-admin @ote.test/user-db-ids-atom)
                            (str "admin/system-permanent-shutdown-notice?test-recipient=" recipient)
                            nil)
        messages (wait-for-outbox 1)
        message (first messages)]
    (is (= 200 (:status response)))
    (is (= {:mode :test :recipient-count 1 :sending? true}
           (:transit response)))
    (is (= 1 (count messages)))
    (is (= recipient (:to message)))
    (is (= email-template/system-permanent-shutdown-notice-subject (:subject message)))
    (is (re-find #"Hyvä Finapin käyttäjä" (get-in message [:body 0 :content])))
    (is (re-find #"Bästa Finap-användare" (get-in message [:body 0 :content])))
    (is (re-find #"14.12.2026" (get-in message [:body 0 :content])))
    (is (re-find #"nap@fintraffic.fi" (get-in message [:body 0 :content])))
    (is (not (re-find #"Lorem ipsum" (get-in message [:body 0 :content]))))))

(deftest system-permanent-shutdown-notice-bulk-send
  (let [response (http-post (:user-id-admin @ote.test/user-db-ids-atom)
                            "admin/system-permanent-shutdown-notice"
                            nil)
        recipient-count (get-in response [:transit :recipient-count])
        messages (wait-for-outbox recipient-count)
        recipients (map :to messages)]
    (is (= 200 (:status response)))
    (is (= :bulk (get-in response [:transit :mode])))
    (is (true? (get-in response [:transit :sending?])))
    (is (pos? recipient-count))
    (is (= recipient-count (count messages)))
    (is (= (count recipients) (count (distinct recipients))))))

(deftest test-user-list-email
  (let [result (try (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                              "admin/user?type=any&search=admin@napoteadmin123.com")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 200 (:status result))
        "Ensure admin user allowed to query users")
    (is (= 1 (count (:transit result)))
        "Ensure admin user gets a list of users")))

(deftest test-user-list-partial-name
  (let [resp (try (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                            "admin/user?type=any&search=userso")
                    (catch clojure.lang.ExceptionInfo e
                      (-> e ex-data)))
        result (:transit resp)]
    (is (= 200 (:status resp))
        "Ensure user found by partial username")
    (is (= "User Userson" (:name (first result))))
    (is (= 1 (count result)))))

(deftest test-user-list-partial-email
  (let [result (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                         "admin/user?type=any&search=napoteadmin123")
        transit (:transit result)]
    (is (= 200 (:status result))
        "Ensure http status code is correct")
    (is (= 1 (count transit))
        "Ensure response result count is correct for user search using a partial email")
    (is (= "admin@napoteadmin123.com" (:email (first transit)))
        "Ensure response email is correct for user search using a partial email")))

(deftest test-user-not-found-name
  (let [result (try (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                              "admin/user?type=any&search=xxxxxxxxyyyyyyyyzzzzzzzzääääääääööööööööåååååååå")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 404 (:status result))
        "Ensure http status code is correct")
    (is (= 0 (count (:transit result)))
        "Ensure no data is returned")))

(deftest test-user-delete-not-found
  (let [result (try (http-delete (:user-id-admin @ote.test/user-db-ids-atom)
                                 "admin/user/000-000-000-000")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 404 (:status result))
        "Ensure http status code is correct")))

(deftest test-user-memberships-not-found-normaluser
  (let [result (try (http-get (:user-id-normal @ote.test/user-db-ids-atom)
                              "admin/member?user=0")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 403 (:status result))
        "Ensure normal user not allowed to query user memberships")
    (is (= 0 (count (:transit result)))
        "Ensure there is no content")))

(deftest test-user-memberships-not-found-admin
  (let [result (try (http-get (:user-id-admin @ote.test/user-db-ids-atom)
                              "admin/member?userid=123")
                    (catch clojure.lang.ExceptionInfo e     ;; sadly clj-http wants to communicate status as exceptions
                      (-> e ex-data)))]
    (is (= 200 (:status result))
        "Ensure admin allowed to query user memberships")
    (is (= 0 (count (:transit result)))
        "Ensure no results on bad userid")))

(deftest test-delete-service-made-by-normaluser
  (let [generated-service (gen/generate s-generators/gen-transport-service)
        modified-service (assoc generated-service ::t-service/transport-operator-id 2)
        response (http-post (:user-id-normal @ote.test/user-db-ids-atom)
                            "transport-service"
                            modified-service)
        parsed-response (:transit response)
        id (::t-service/id parsed-response)
        deleted-response (http-post (:user-id-admin @ote.test/user-db-ids-atom)
                                    (str "admin/transport-service/delete")
                                    {:id id})
        auditlog (last (fetch
                         (:db ote.test/*ote*)
                         ::auditlog/auditlog
                         #{::auditlog/id ::auditlog/event-attributes ::auditlog/event-type}
                         {}))]
    (is (= true (not (nil? deleted-response))))
    (is (= 200 (:status deleted-response)))
    (is (= :delete-service (get auditlog ::auditlog/event-type)))))
