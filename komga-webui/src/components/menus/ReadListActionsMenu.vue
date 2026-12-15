<template>
  <div>
    <v-menu offset-y v-if="isAdmin || dashboardHide || dashboardPin" v-model="menuState">
      <template v-slot:activator="{ on }">
        <v-btn icon v-on="on" @click.prevent="">
          <v-icon>mdi-dots-vertical</v-icon>
        </v-btn>
      </template>
      <v-list dense>
        <v-list-item @click="addToDashboard" v-if="dashboardPin">
          <v-list-item-title>{{ $t('menu.add_to_dashboard') }}</v-list-item-title>
        </v-list-item>
        <v-list-item @click="hideFromDashboard" v-if="dashboardHide">
          <v-list-item-title>{{ $t('menu.hide_from_dashboard') }}</v-list-item-title>
        </v-list-item>
        <v-list-item @click="promptDeleteReadList"
                     class="list-danger" v-if="isAdmin">
          <v-list-item-title>{{ $t('menu.delete') }}</v-list-item-title>
        </v-list-item>
      </v-list>
    </v-menu>
  </div>
</template>
<script lang="ts">
import Vue from 'vue'
import {ReadListDto} from '@/types/komga-readlists'
import {DASHBOARD_DISMISSAL_CHANGED, DASHBOARD_PIN_CHANGED} from '@/types/events'
import {ForkCapability} from '@/services/shabbyfork.service'

export default Vue.extend({
  name: 'ReadListActionsMenu',
  data: function () {
    return {
      menuState: false,
      // ShabbyFork: whether the server supports "Add to dashboard" (resolved once; cached service-side).
      dashboardPin: false,
    }
  },
  async created() {
    this.dashboardPin = await this.$shabbyfork.hasCapability(ForkCapability.DASHBOARD_PIN)
  },
  props: {
    readList: {
      type: Object as () => ReadListDto,
      required: true,
    },
    menu: {
      type: Boolean,
      default: false,
    },
    // ShabbyFork: when true, the menu offers hiding this reading list from the dashboard.
    dashboardHide: {
      type: Boolean,
      default: false,
    },
  },
  watch: {
    menuState (val) {
      this.$emit('update:menu', val)
    },
  },
  computed: {
    isAdmin (): boolean {
      return this.$store.getters.meAdmin
    },
  },
  methods: {
    promptDeleteReadList () {
      this.$store.dispatch('dialogDeleteReadList', this.readList)
    },
    async hideFromDashboard () {
      await this.$shabbyfork.dismiss('READLIST', this.readList.id)
      this.$eventHub.$emit(DASHBOARD_DISMISSAL_CHANGED)
    },
    async addToDashboard () {
      await this.$shabbyfork.pin('READLIST', this.readList.id)
      this.$eventHub.$emit(DASHBOARD_PIN_CHANGED)
    },
  },
})
</script>
<style scoped>
@import "../../styles/list-warning.css";
</style>
