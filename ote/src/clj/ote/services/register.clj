(ns ote.services.register
  (:require [compojure.core :refer [routes POST]]
            [com.stuartsierra.component :as component]
            [ote.db.user :as user]
            [ote.components.http :as http]
            [specql.core :as specql]))

(defn- accept-tos [db user form-data]
  (if (= (:email (:user user)) (:user-email form-data))
    (do
      (specql/update! db ::user/user
                      {::user/seen-tos? true}
                      {::user/id (:id (:user user))})
      (http/transit-response "OK" 200))
    (http/transit-response "ERROR!" 401)))

(defn- register-routes
  "Unauthenticated routes"
  [db email config]
  (routes
    (POST "/register/tos" {form-data :body
                           user :user}
      (accept-tos db user (http/transit-request form-data)))))

(defrecord Register [config]
  component/Lifecycle
  (start [{:keys [db email http] :as this}]
    (assoc
      this ::stop
           [(http/publish! http {:authenticated? false} (register-routes db email config))]))
  (stop [{stop ::stop :as this}]
    (doseq [s stop]
      (s))
    (dissoc this ::stop)))
